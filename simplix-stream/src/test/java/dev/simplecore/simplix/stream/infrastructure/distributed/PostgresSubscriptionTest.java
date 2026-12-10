package dev.simplecore.simplix.stream.infrastructure.distributed;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * When the listener tells that it listens again, on a PostgreSQL that is started for the test:
 * only after a time in which the notifications of the other instances could not arrive.
 */
@DisplayName("PostgresSubscription (PostgreSQL)")
class PostgresSubscriptionTest {

    private static final Duration RETRY_INTERVAL = Duration.ofMillis(200);
    private static EmbeddedPostgres postgres;

    private final AtomicBoolean unreachable = new AtomicBoolean();
    /** One entry per call of the callback: whether the subscription listened when it was called. */
    private final List<Boolean> listeningAgain = new CopyOnWriteArrayList<>();
    private String channel;
    private PostgresSubscription subscription;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @BeforeEach
    void createSubscription() throws Exception {
        channel = "test_sub_" + System.nanoTime();
        DataSource database = postgres.getPostgresDatabase();
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenAnswer(invocation -> {
            if (unreachable.get()) {
                throw new SQLException("the database is not reachable");
            }
            return database.getConnection();
        });
        subscription = new PostgresSubscription(dataSource, List.of(channel), (name, payload) -> { },
                () -> listeningAgain.add(subscription.isSubscribed()), RETRY_INTERVAL);
    }

    @AfterEach
    void stop() {
        subscription.stop();
    }

    private void awaitSubscribed() {
        await().atMost(10, TimeUnit.SECONDS).until(subscription::isSubscribed);
    }

    /** What a restart or a failover of the database does to the session that listens. */
    private void endListeningConnection() throws Exception {
        try (Connection admin = postgres.getPostgresDatabase().getConnection();
             Statement statement = admin.createStatement()) {
            statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                    + "WHERE pid <> pg_backend_pid() AND query = 'LISTEN " + channel + "'");
        }
    }

    @Test
    @DisplayName("a first attempt that succeeds at once is not told: nothing was missed")
    void firstAttemptSucceeds() {
        subscription.start();
        awaitSubscribed();

        await().during(RETRY_INTERVAL.multipliedBy(5)).atMost(10, TimeUnit.SECONDS)
                .until(listeningAgain::isEmpty);
    }

    @Test
    @DisplayName("a later attempt that succeeds after the first one failed is told once, while it listens")
    void laterAttemptSucceeds() {
        unreachable.set(true);
        subscription.start();
        assertThat(subscription.isSubscribed()).isFalse();
        assertThat(listeningAgain).isEmpty();

        unreachable.set(false);
        awaitSubscribed();

        await().atMost(10, TimeUnit.SECONDS).until(() -> !listeningAgain.isEmpty());
        await().during(RETRY_INTERVAL.multipliedBy(5)).atMost(10, TimeUnit.SECONDS)
                .until(() -> listeningAgain.equals(List.of(true)));
    }

    @Test
    @DisplayName("a connection that was lost and stands again is told every time, while it listens")
    void lostConnectionIsRestored() throws Exception {
        subscription.start();
        awaitSubscribed();

        endListeningConnection();
        await().atMost(10, TimeUnit.SECONDS).until(() -> listeningAgain.size() == 1);

        awaitSubscribed();
        endListeningConnection();
        await().atMost(10, TimeUnit.SECONDS).until(() -> listeningAgain.size() == 2);

        assertThat(listeningAgain).containsExactly(true, true);
    }
}
