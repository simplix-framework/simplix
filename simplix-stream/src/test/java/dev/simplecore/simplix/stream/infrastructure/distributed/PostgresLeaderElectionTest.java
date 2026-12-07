package dev.simplecore.simplix.stream.infrastructure.distributed;

import com.zaxxer.hikari.HikariDataSource;
import dev.simplecore.simplix.stream.config.StreamProperties;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Two instances, each with a pool of its own, elect a leader on a PostgreSQL that is started
 * for the test.
 */
@DisplayName("PostgresLeaderElection (PostgreSQL)")
class PostgresLeaderElectionTest {

    private static final String KEY = "metrics:site=1";
    private static EmbeddedPostgres postgres;

    private ScheduledExecutorService scheduler;
    private HikariDataSource poolA;
    private HikariDataSource poolB;
    private PostgresLeaderElection a;
    private PostgresLeaderElection b;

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
    void startTwoInstances() {
        StreamProperties properties = new StreamProperties();
        properties.getDistributed().getLeaderElection().setRenewInterval(Duration.ofMillis(200));
        scheduler = Executors.newScheduledThreadPool(2);
        poolA = pool();
        poolB = pool();
        a = new PostgresLeaderElection(poolA, scheduler, "instance-a", properties);
        b = new PostgresLeaderElection(poolB, scheduler, "instance-b", properties);
    }

    @AfterEach
    void stop() {
        a.releaseAll();
        b.releaseAll();
        scheduler.shutdownNow();
        poolA.close();
        poolB.close();
    }

    private static HikariDataSource pool() {
        HikariDataSource pool = new HikariDataSource();
        pool.setJdbcUrl("jdbc:postgresql://localhost:" + postgres.getPort() + "/postgres");
        pool.setUsername("postgres");
        pool.setMaximumPoolSize(3);
        // As Hibernate is usually handed its connections
        pool.setAutoCommit(false);
        return pool;
    }

    @Test
    @DisplayName("one of two instances leads a key, and both name it")
    void oneInstanceLeads() {
        List<Boolean> toldA = new CopyOnWriteArrayList<>();

        assertThat(a.tryBecomeLeader(KEY, toldA::add)).isTrue();
        assertThat(b.tryBecomeLeader(KEY, acquired -> { })).isFalse();

        assertThat(toldA).containsExactly(true);
        assertThat(a.isLeader(KEY)).isTrue();
        assertThat(b.isLeader(KEY)).isFalse();
        assertThat(a.getLeader(KEY)).isEqualTo("instance-a");
        assertThat(b.getLeader(KEY)).isEqualTo("instance-a");
        assertThat(a.getLeadershipCount()).isEqualTo(1);
        // Asking again changes nothing, and another key is led beside it
        assertThat(a.tryBecomeLeader(KEY, null)).isTrue();
        assertThat(b.tryBecomeLeader("metrics:site=2", null)).isTrue();
        assertThat(a.getLeader("metrics:site=2")).isEqualTo("instance-b");
        // The instance that leads nothing keeps no connection
        b.releaseLeadership("metrics:site=2");
        assertThat(poolB.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    @Test
    @DisplayName("a released key has no leader, its connection goes back to the pool, and the other instance can lead")
    void releaseLetsTheOtherLead() {
        List<Boolean> toldA = new CopyOnWriteArrayList<>();
        a.tryBecomeLeader(KEY, toldA::add);
        assertThat(poolA.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);

        a.releaseLeadership(KEY);

        assertThat(toldA).containsExactly(true, false);
        assertThat(a.isLeader(KEY)).isFalse();
        assertThat(a.getLeader(KEY)).isNull();
        assertThat(poolA.getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThat(b.tryBecomeLeader(KEY, null)).isTrue();
        assertThat(a.getLeader(KEY)).isEqualTo("instance-b");
    }

    @Test
    @DisplayName("an instance whose connection is ended is told it no longer leads, and the other instance can lead")
    void endedConnectionEndsLeadership() throws Exception {
        List<Boolean> toldA = new CopyOnWriteArrayList<>();
        a.tryBecomeLeader(KEY, toldA::add);

        try (Connection admin = postgres.getPostgresDatabase().getConnection();
             Statement statement = admin.createStatement()) {
            statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                    + "WHERE application_name = 'simplix-stream:instance-a'");
        }

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(toldA).containsExactly(true, false));
        assertThat(a.isLeader(KEY)).isFalse();
        assertThat(a.getLeadershipCount()).isZero();
        assertThat(b.tryBecomeLeader(KEY, null)).isTrue();
        // The instance leads again on a new connection
        b.releaseLeadership(KEY);
        assertThat(a.tryBecomeLeader(KEY, null)).isTrue();
    }
}
