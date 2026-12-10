package dev.simplecore.simplix.stream.infrastructure.distributed;

import lombok.extern.slf4j.Slf4j;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.context.SmartLifecycle;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * Listens on the PostgreSQL channels of the other instances.
 * <p>
 * It keeps one connection of the application's {@code DataSource} for as long as it runs:
 * {@code LISTEN} belongs to a session, and the notifications of the other instances arrive on
 * it. A pool therefore serves the application with one connection fewer.
 * <p>
 * The first attempt is made within the start, so a {@code DataSource} that is not PostgreSQL
 * stops the start with its reason. A database that cannot be reached does not: the listener
 * tries again after {@link #RETRY_INTERVAL} until it stands, and does the same when the
 * connection is lost later (a restart, a failover). What the other instances publish
 * meanwhile is not received, and PostgreSQL keeps none of it: once the listener listens again
 * after such a time it runs the callback it was given, so the instance can make its clients read
 * their data again. A first attempt that succeeds within the start missed nothing and runs no
 * callback.
 */
@Slf4j
public class PostgresSubscription implements SmartLifecycle {

    /** The pause between two attempts to listen while the database cannot be reached. */
    static final Duration RETRY_INTERVAL = Duration.ofSeconds(5);

    /** How long one wait for notifications lasts; a stop is seen after it at the latest. */
    static final int WAIT_MILLIS = 1000;

    /** After this long without a notification the connection is asked whether it still stands. */
    static final Duration IDLE_CHECK_INTERVAL = Duration.ofSeconds(10);

    private static final int VALIDATION_TIMEOUT_SECONDS = 5;

    private final DataSource dataSource;
    private final List<String> channels;
    private final BiConsumer<String, String> handler;
    private final Runnable onListeningAgain;
    private final Duration retryInterval;

    private volatile boolean running;
    private volatile boolean subscribed;
    private volatile Thread listener;

    /**
     * @param dataSource the PostgreSQL database every instance connects to
     * @param channels   the channels to listen on
     * @param handler    takes the channel a notification arrived on and its payload
     * @param onListeningAgain runs on the listening thread each time the listener listens on
     *                   every channel again after a time in which it did not; it has to return
     *                   at once, because no notification is read while it runs
     */
    public PostgresSubscription(DataSource dataSource, List<String> channels,
                                BiConsumer<String, String> handler, Runnable onListeningAgain) {
        this(dataSource, channels, handler, onListeningAgain, RETRY_INTERVAL);
    }

    PostgresSubscription(DataSource dataSource, List<String> channels, BiConsumer<String, String> handler,
                         Runnable onListeningAgain, Duration retryInterval) {
        this.dataSource = dataSource;
        this.channels = List.copyOf(channels);
        this.handler = handler;
        this.onListeningAgain = onListeningAgain;
        this.retryInterval = retryInterval;
    }

    @Override
    public void start() {
        running = true;
        Connection first = null;
        try {
            first = open();
        } catch (SQLException e) {
            log.warn("PostgreSQL cannot be reached, stream data of the other instances is not received; "
                    + "next attempt in {} s: {}", retryInterval.toSeconds(), e.toString());
        }
        Connection opened = first;
        Thread thread = new Thread(() -> run(opened), "stream-postgres-listener");
        thread.setDaemon(true);
        listener = thread;
        thread.start();
    }

    private void run(Connection first) {
        Connection connection = first;
        // Whether notifications could have been missed since the start
        boolean missed = first == null;
        while (running) {
            if (connection == null) {
                if (!pause()) {
                    return;
                }
                try {
                    connection = open();
                } catch (SQLException | RuntimeException e) {
                    log.warn("PostgreSQL cannot be reached, stream data of the other instances is not received; "
                            + "next attempt in {} s: {}", retryInterval.toSeconds(), e.toString());
                    continue;
                }
            }
            subscribed = true;
            log.info("Subscribed to the PostgreSQL channels of the other instances");
            if (missed) {
                // Only now: LISTEN is in effect on every channel, so whoever reads its data
                // again because of this call misses nothing that is published from here on
                tellListeningAgain();
            }
            try {
                listen(connection);
            } catch (SQLException | RuntimeException e) {
                if (running) {
                    log.warn("The PostgreSQL connection that listens for the other instances is lost, their "
                            + "stream data is not received; next attempt in {} s: {}",
                            retryInterval.toSeconds(), e.toString());
                }
            } finally {
                subscribed = false;
                missed = true;
                discard(connection);
                connection = null;
            }
        }
    }

    /** A callback that fails is not a lost connection: the listener goes on listening. */
    private void tellListeningAgain() {
        try {
            onListeningAgain.run();
        } catch (RuntimeException e) {
            log.warn("The callback for listening again on the PostgreSQL channels failed: {}", e.toString());
        }
    }

    /**
     * Take a connection and listen on the channels with it.
     *
     * @throws IllegalStateException when the {@code DataSource} is not PostgreSQL
     */
    private Connection open() throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            if (!connection.isWrapperFor(PGConnection.class)) {
                String product = connection.getMetaData().getDatabaseProductName();
                connection.close();
                throw new IllegalStateException("simplix.stream.distributed.broker=POSTGRES needs a PostgreSQL "
                        + "DataSource: this one connects to " + product);
            }
            // LISTEN takes effect when its transaction commits
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                for (String channel : channels) {
                    statement.execute("LISTEN " + channel);
                }
            }
            return connection;
        } catch (SQLException e) {
            discard(connection);
            throw e;
        }
    }

    private void listen(Connection connection) throws SQLException {
        PGConnection postgres = connection.unwrap(PGConnection.class);
        long lastSeen = System.nanoTime();
        while (running) {
            PGNotification[] notifications = postgres.getNotifications(WAIT_MILLIS);
            if (notifications == null || notifications.length == 0) {
                if (System.nanoTime() - lastSeen >= IDLE_CHECK_INTERVAL.toNanos()) {
                    if (!connection.isValid(VALIDATION_TIMEOUT_SECONDS)) {
                        throw new SQLException("the connection is no longer valid");
                    }
                    lastSeen = System.nanoTime();
                }
                continue;
            }
            lastSeen = System.nanoTime();
            for (PGNotification notification : notifications) {
                handler.accept(notification.getName(), notification.getParameter());
            }
        }
    }

    /**
     * Close the connection itself, not hand it back: its session listens, and after a failure
     * it is broken. A pool replaces it.
     */
    private static void discard(Connection connection) {
        try {
            connection.abort(Runnable::run);
        } catch (SQLException | RuntimeException e) {
            log.debug("Listening connection not aborted: {}", e.toString());
        }
        try {
            connection.close();
        } catch (SQLException | RuntimeException e) {
            log.debug("Listening connection closed with: {}", e.toString());
        }
    }

    /** @return false when the listener was stopped while it waited */
    private boolean pause() {
        try {
            Thread.sleep(retryInterval.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return running;
    }

    @Override
    public void stop() {
        running = false;
        Thread thread = listener;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(WAIT_MILLIS * 3L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * @return true while this instance listens on the channels of the other instances
     */
    public boolean isSubscribed() {
        return subscribed;
    }
}
