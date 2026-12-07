package dev.simplecore.simplix.stream.autoconfigure.wiring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zaxxer.hikari.HikariDataSource;
import dev.simplecore.simplix.core.event.GenericEvent;
import dev.simplecore.simplix.core.jackson.SimpliXEnumSerializer;
import dev.simplecore.simplix.stream.core.broadcast.BroadcastService;
import dev.simplecore.simplix.stream.core.broadcast.MessageSender;
import dev.simplecore.simplix.stream.core.broadcast.MessageSenderRegistry;
import dev.simplecore.simplix.stream.core.model.StreamMessage;
import dev.simplecore.simplix.stream.core.model.SubscriptionKey;
import dev.simplecore.simplix.stream.eventsource.EventSubscriberRegistry;
import dev.simplecore.simplix.stream.eventsource.SimpliXStreamEventSource;
import dev.simplecore.simplix.stream.infrastructure.distributed.PostgresBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.distributed.PostgresSubscription;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Two application contexts, each an instance of its own, joined by a PostgreSQL that is started
 * for the test: an event raised on the instance without a subscriber has to reach the session
 * connected to the other one, and that session has to be written the same JSON a session on the
 * raising instance is written. The object mapper serializes an enum the way the SimpliX starter
 * does, as an object, which a plain mapper cannot read back into the enum.
 */
@DisplayName("PostgreSQL broker between two instances (PostgreSQL)")
class PostgresBrokerTwoInstanceTest {

    private static final String RESOURCE = "staff-call";
    private static final String EVENT_TYPE = "StaffCallChanged";
    private static EmbeddedPostgres postgres;

    enum Urgency { NORMAL, URGENT }

    record Call(String callId, Urgency urgency, String note) {
        Call(String callId, Urgency urgency) {
            this(callId, urgency, null);
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class App {
        @Bean
        @SuppressWarnings({"rawtypes", "unchecked"})
        ObjectMapper objectMapper() {
            SimpleModule enums = new SimpleModule();
            enums.addSerializer((Class) Enum.class, new SimpliXEnumSerializer());
            return new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(enums);
        }

        @Bean
        SimpliXStreamEventSource staffCallEventSource() {
            return new SimpliXStreamEventSource() {
                @Override
                public String getResource() {
                    return RESOURCE;
                }

                @Override
                public String getEventType() {
                    return EVENT_TYPE;
                }

                @Override
                public Map<String, Object> extractParams(Object payload) {
                    return Map.of();
                }

                @Override
                public Object extractData(Object payload) {
                    return payload;
                }
            };
        }
    }

    /** A session's sender that keeps the JSON it would write to the client. */
    private static final class Recorder implements MessageSender {
        final List<String> written = new CopyOnWriteArrayList<>();
        private final ObjectMapper objectMapper;

        Recorder(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
        }

        @Override
        public boolean send(StreamMessage message) {
            try {
                written.add(message.serialize(objectMapper));
                return true;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean isActive() {
            return true;
        }

        @Override
        public void close() {
        }
    }

    private ConfigurableApplicationContext a;
    private ConfigurableApplicationContext b;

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
        String channel = "test_two_" + System.nanoTime();
        a = start("instance-a", channel);
        b = start("instance-b", channel);
        awaitSubscribed(a);
        awaitSubscribed(b);
    }

    @AfterEach
    void stop() {
        if (a != null) {
            a.close();
        }
        if (b != null) {
            b.close();
        }
    }

    private static ConfigurableApplicationContext start(String instanceId, String channel) {
        return new SpringApplicationBuilder(App.class).web(WebApplicationType.SERVLET).properties(
                "server.port=0",
                "spring.datasource.url=jdbc:postgresql://localhost:" + postgres.getPort() + "/postgres",
                "spring.datasource.username=postgres",
                "spring.datasource.hikari.maximum-pool-size=4",
                "spring.datasource.hikari.minimum-idle=1",
                "simplix.stream.event-source.enabled=true",
                "simplix.stream.instance-id=" + instanceId,
                "simplix.stream.distributed.broker=POSTGRES",
                "simplix.stream.distributed.postgres.channel=" + channel).run();
    }

    private static void awaitSubscribed(ConfigurableApplicationContext instance) {
        await().atMost(20, TimeUnit.SECONDS).until(() -> instance.getBean(PostgresSubscription.class).isSubscribed());
    }

    private static Recorder session(ConfigurableApplicationContext instance, String sessionId) {
        Recorder recorder = new Recorder(instance.getBean(ObjectMapper.class));
        instance.getBean(MessageSenderRegistry.class).registerSender(sessionId, recorder);
        instance.getBean(EventSubscriberRegistry.class)
                .addSubscriber(SubscriptionKey.of(RESOURCE, Map.of("timezone", "Asia/Seoul")), sessionId);
        return recorder;
    }

    private static void raise(ConfigurableApplicationContext instance, Object payload) {
        instance.publishEvent(GenericEvent.builder().eventType(EVENT_TYPE).aggregateId(RESOURCE).payload(payload).build());
    }

    @Test
    @DisplayName("the PostgreSQL broker is the broadcaster and the transports register their senders on it")
    void brokerIsWired() {
        BroadcastService broadcaster = a.getBean(BroadcastService.class);
        assertThat(broadcaster).isInstanceOf(PostgresBroadcaster.class);
        assertThat(broadcaster.reachesOtherInstances()).isTrue();
        assertThat(broadcaster.isAvailable()).isTrue();
        assertThat(a.getBean(MessageSenderRegistry.class)).isSameAs(broadcaster);
    }

    @Test
    @DisplayName("an event raised on the instance without subscribers reaches the session on the other instance")
    void eventReachesTheOtherInstance() {
        Recorder board = session(b, "session-b");

        raise(a, new Call("c-1", Urgency.URGENT));

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(board.written).hasSize(1));
        assertThat(board.written.get(0)).contains("c-1").contains("URGENT");
    }

    @Test
    @DisplayName("the session on the other instance is written the same JSON as a session on the raising instance")
    void bothInstancesWriteTheSameJson() {
        Recorder desk = session(a, "session-a");
        Recorder board = session(b, "session-b");

        raise(a, new Call("c-2", Urgency.NORMAL));

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(board.written).hasSize(1));
        assertThat(desk.written).hasSize(1);
        assertThat(board.written.get(0)).isEqualTo(desk.written.get(0));
    }

    @Test
    @DisplayName("a message NOTIFY cannot carry reaches the raising instance's sessions only, and the next one crosses")
    void oversizedMessageStaysOnItsInstance() {
        Recorder desk = session(a, "session-a");
        Recorder board = session(b, "session-b");

        raise(a, new Call("c-long", Urgency.NORMAL, "x".repeat(PostgresBroadcaster.MAX_PAYLOAD_BYTES)));
        raise(a, new Call("c-short", Urgency.NORMAL));

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(board.written).hasSize(1));
        assertThat(board.written.get(0)).contains("c-short");
        assertThat(desk.written).hasSize(2);
    }

    @Test
    @DisplayName("an instance whose listening connection is ended listens again, and its pool serves as before")
    void listensAgainAfterItsConnectionIsEnded() throws Exception {
        Recorder board = session(b, "session-b");
        PostgresSubscription subscription = b.getBean(PostgresSubscription.class);

        // What a restart or a failover of the database does to the session that listens
        try (Connection admin = postgres.getPostgresDatabase().getConnection();
             Statement statement = admin.createStatement()) {
            statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                    + "WHERE pid <> pg_backend_pid() AND query LIKE 'LISTEN %'");
        }
        await().atMost(5, TimeUnit.SECONDS).until(() -> !subscription.isSubscribed());
        assertThat(b.getBean(BroadcastService.class).isAvailable()).isFalse();

        awaitSubscribed(b);
        awaitSubscribed(a);
        raise(a, new Call("c-again", Urgency.URGENT));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(board.written).hasSize(1));

        // The ended connection was not handed back to the pool as a usable one
        HikariDataSource pool = b.getBean(DataSource.class).unwrap(HikariDataSource.class);
        for (int i = 0; i < pool.getMaximumPoolSize() * 2; i++) {
            try (Connection connection = pool.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT 1")) {
                assertThat(result.next()).isTrue();
            }
        }
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
    }
}
