package dev.simplecore.simplix.stream.infrastructure.distributed;

import dev.simplecore.simplix.stream.config.StreamProperties;
import lombok.extern.slf4j.Slf4j;
import org.postgresql.PGConnection;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * PostgreSQL-based leader election for distributed scheduler coordination.
 * <p>
 * The leader of a subscription key is the instance whose database session holds the advisory
 * lock of that key. The locks of an instance are held on one connection of the application's
 * {@code DataSource}, kept only while the instance leads at least one key. PostgreSQL releases
 * the locks of a session that ends, so an instance that stops or loses its connection stops
 * leading without anything left to expire.
 */
@Slf4j
public class PostgresLeaderElection implements LeaderElection {

    private static final String LEADER_KEY_PREFIX = "stream:leader:";
    private static final String APPLICATION_NAME_PREFIX = "simplix-stream:";
    private static final int VALIDATION_TIMEOUT_SECONDS = 5;
    private static final Consumer<Boolean> NO_CALLBACK = acquired -> { };

    private final DataSource dataSource;
    private final ScheduledExecutorService scheduler;
    private final String instanceId;
    private final Duration checkInterval;
    private final String keyPrefix;

    // The connection, its check and the keys held on it change together, under this lock.
    // Callbacks are called outside it: they take the scheduler manager's lock.
    private final Object lock = new Object();
    private final Map<String, Consumer<Boolean>> held = new LinkedHashMap<>();
    private Connection connection;
    private ScheduledFuture<?> check;

    public PostgresLeaderElection(
            DataSource dataSource,
            ScheduledExecutorService scheduler,
            String instanceId,
            StreamProperties properties) {
        this.dataSource = dataSource;
        this.scheduler = scheduler;
        this.instanceId = instanceId;
        this.checkInterval = properties.getDistributed().getLeaderElection().getRenewInterval();
        this.keyPrefix = properties.getDistributed().getRegistry().getKeyPrefix();
    }

    /**
     * Attempt to become leader for a subscription key.
     *
     * @param subscriptionKey the subscription key
     * @param callback        callback invoked when leadership status changes
     * @return true if this instance became leader
     */
    @Override
    public boolean tryBecomeLeader(String subscriptionKey, Consumer<Boolean> callback) {
        synchronized (lock) {
            if (held.containsKey(subscriptionKey)) {
                return true;
            }
            try {
                if (!tryLock(lockConnection(), subscriptionKey)) {
                    returnConnectionWhenUnused();
                    log.debug("Failed to acquire leadership for {}: another instance leads", subscriptionKey);
                    return false;
                }
            } catch (SQLException e) {
                log.error("Error during leader election for {}: {}", subscriptionKey, e.getMessage());
                returnConnectionWhenUnused();
                return false;
            }
            held.put(subscriptionKey, callback != null ? callback : NO_CALLBACK);
        }
        log.info("Acquired leadership for: {} (instance: {})", subscriptionKey, instanceId);
        if (callback != null) {
            callback.accept(true);
        }
        return true;
    }

    /**
     * Check if this instance is leader for a subscription key.
     *
     * @param subscriptionKey the subscription key
     * @return true if this instance is leader
     */
    @Override
    public boolean isLeader(String subscriptionKey) {
        synchronized (lock) {
            return held.containsKey(subscriptionKey);
        }
    }

    /**
     * Release leadership for a subscription key.
     *
     * @param subscriptionKey the subscription key
     */
    @Override
    public void releaseLeadership(String subscriptionKey) {
        Consumer<Boolean> callback;
        synchronized (lock) {
            callback = held.remove(subscriptionKey);
            if (callback == null) {
                return;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT pg_advisory_unlock(hashtextextended(?, 0))")) {
                statement.setString(1, lockName(subscriptionKey));
                statement.execute();
                log.info("Released leadership for: {} (instance: {})", subscriptionKey, instanceId);
            } catch (SQLException e) {
                log.error("Error releasing leadership for {}: {}", subscriptionKey, e.getMessage());
            }
            returnConnectionWhenUnused();
        }
        callback.accept(false);
    }

    /**
     * Release all leadership held by this instance.
     */
    @Override
    public void releaseAll() {
        log.info("Releasing all leadership (instance: {})", instanceId);
        String[] keys;
        synchronized (lock) {
            keys = held.keySet().toArray(new String[0]);
        }
        for (String key : keys) {
            releaseLeadership(key);
        }
    }

    /**
     * Get the current leader for a subscription key.
     *
     * @param subscriptionKey the subscription key
     * @return the leader instance ID, or null if no leader
     */
    @Override
    public String getLeader(String subscriptionKey) {
        if (isLeader(subscriptionKey)) {
            return instanceId;
        }
        // The session that holds the advisory lock of the key names its instance
        String sql = "SELECT a.application_name FROM pg_locks l "
                + "JOIN pg_stat_activity a ON a.pid = l.pid "
                + "CROSS JOIN (SELECT hashtextextended(?, 0) AS h) k "
                + "WHERE l.locktype = 'advisory' AND l.granted AND l.objsubid = 1 "
                + "AND l.database = (SELECT oid FROM pg_database WHERE datname = current_database()) "
                + "AND l.classid::bigint = ((k.h >> 32) & 4294967295) "
                + "AND l.objid::bigint = (k.h & 4294967295)";
        try (Connection reader = dataSource.getConnection();
             PreparedStatement statement = reader.prepareStatement(sql)) {
            statement.setString(1, lockName(subscriptionKey));
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    String name = result.getString(1);
                    if (name != null && name.startsWith(APPLICATION_NAME_PREFIX)) {
                        return name.substring(APPLICATION_NAME_PREFIX.length());
                    }
                }
                return null;
            } finally {
                if (!reader.getAutoCommit()) {
                    reader.rollback();
                }
            }
        } catch (SQLException e) {
            log.error("Error getting leader for {}: {}", subscriptionKey, e.getMessage());
            return null;
        }
    }

    /**
     * Get the number of keys this instance is leader for.
     *
     * @return the count
     */
    @Override
    public int getLeadershipCount() {
        synchronized (lock) {
            return held.size();
        }
    }

    private boolean tryLock(Connection target, String subscriptionKey) throws SQLException {
        try (PreparedStatement statement = target.prepareStatement(
                "SELECT pg_try_advisory_lock(hashtextextended(?, 0))")) {
            statement.setString(1, lockName(subscriptionKey));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() && result.getBoolean(1);
            }
        }
    }

    /** The connection the locks are held on, taken when the first key is asked for. */
    private Connection lockConnection() throws SQLException {
        if (connection != null) {
            return connection;
        }
        Connection taken = dataSource.getConnection();
        try {
            if (!taken.isWrapperFor(PGConnection.class)) {
                String product = taken.getMetaData().getDatabaseProductName();
                throw new SQLException("simplix.stream.distributed.broker=POSTGRES needs a PostgreSQL "
                        + "DataSource: this one connects to " + product);
            }
            // A session lock outlives a transaction, and nothing here is to be rolled back
            taken.setAutoCommit(true);
            try (PreparedStatement statement = taken.prepareStatement(
                    "SELECT set_config('application_name', ?, false)")) {
                statement.setString(1, APPLICATION_NAME_PREFIX + instanceId);
                statement.execute();
            }
        } catch (SQLException e) {
            closeQuietly(taken);
            throw e;
        }
        connection = taken;
        check = scheduler.scheduleAtFixedRate(this::checkConnection,
                checkInterval.toMillis(), checkInterval.toMillis(), TimeUnit.MILLISECONDS);
        return taken;
    }

    /** Hand the connection back once no key is held on it, as the session a pool expects. */
    private void returnConnectionWhenUnused() {
        if (connection == null || !held.isEmpty()) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_advisory_unlock_all(), set_config('application_name', '', false)")) {
            statement.execute();
            closeQuietly(connection);
        } catch (SQLException e) {
            discard(connection);
        }
        forgetConnection();
    }

    private void forgetConnection() {
        connection = null;
        if (check != null) {
            check.cancel(false);
            check = null;
        }
    }

    /**
     * The locks end with their session: once the connection no longer stands, this instance
     * leads nothing, and the schedulers are told.
     */
    private void checkConnection() {
        Map<String, Consumer<Boolean>> lost;
        synchronized (lock) {
            if (connection == null || stands(connection)) {
                return;
            }
            lost = new HashMap<>(held);
            held.clear();
            discard(connection);
            forgetConnection();
        }
        lost.forEach((key, callback) -> {
            log.warn("Lost leadership for: {} (the PostgreSQL connection that held it is gone)", key);
            callback.accept(false);
        });
    }

    private static boolean stands(Connection target) {
        try {
            return target.isValid(VALIDATION_TIMEOUT_SECONDS);
        } catch (SQLException e) {
            return false;
        }
    }

    private static void discard(Connection target) {
        try {
            target.abort(Runnable::run);
        } catch (SQLException | RuntimeException e) {
            log.debug("Leader connection not aborted: {}", e.toString());
        }
        closeQuietly(target);
    }

    private static void closeQuietly(Connection target) {
        try {
            target.close();
        } catch (SQLException | RuntimeException e) {
            log.debug("Leader connection closed with: {}", e.toString());
        }
    }

    private String lockName(String subscriptionKey) {
        return keyPrefix + LEADER_KEY_PREFIX + subscriptionKey;
    }
}
