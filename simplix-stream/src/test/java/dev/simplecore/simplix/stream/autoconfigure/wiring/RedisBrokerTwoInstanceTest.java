package dev.simplecore.simplix.stream.autoconfigure.wiring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.simplecore.simplix.core.event.GenericEvent;
import dev.simplecore.simplix.core.jackson.SimpliXEnumSerializer;
import dev.simplecore.simplix.stream.core.broadcast.BroadcastService;
import dev.simplecore.simplix.stream.core.broadcast.MessageSender;
import dev.simplecore.simplix.stream.core.broadcast.MessageSenderRegistry;
import dev.simplecore.simplix.stream.core.model.StreamMessage;
import dev.simplecore.simplix.stream.core.model.SubscriptionKey;
import dev.simplecore.simplix.stream.eventsource.EventSubscriberRegistry;
import dev.simplecore.simplix.stream.eventsource.SimpliXStreamEventSource;
import dev.simplecore.simplix.stream.infrastructure.distributed.RedisSubscription;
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

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Two application contexts, each an instance of its own, joined by a real Redis on
 * {@code localhost:6379}: an event raised on the instance without a subscriber has to reach the
 * session connected to the other one, and that session has to be written the same JSON a session
 * on the raising instance is written. The object mapper serializes an enum the way the SimpliX
 * starter does, as an object, which a plain mapper cannot read back into the enum.
 * <p>
 * Skipped when no Redis answers on {@code localhost:6379}.
 */
@DisplayName("Redis broker between two instances (Redis)")
class RedisBrokerTwoInstanceTest {

    private static final String RESOURCE = "staff-call";
    private static final String EVENT_TYPE = "StaffCallChanged";
    private static boolean redisAvailable;

    enum Urgency { NORMAL, URGENT }

    record Call(String callId, Urgency urgency) {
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
    static void lookForRedis() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", 6379), 500);
            redisAvailable = true;
        } catch (Exception e) {
            redisAvailable = false;
        }
    }

    @BeforeEach
    void startTwoInstances() {
        assumeTrue(redisAvailable, "Redis is not available on localhost:6379 - skipping");
        String prefix = "test:two:" + System.nanoTime() + ":";
        a = start("instance-a", prefix);
        b = start("instance-b", prefix);
        // The subscription starts beside the application's start, not within it
        await().atMost(10, TimeUnit.SECONDS).until(() -> a.getBean(RedisSubscription.class).isSubscribed()
                && b.getBean(RedisSubscription.class).isSubscribed());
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

    private static ConfigurableApplicationContext start(String instanceId, String prefix) {
        return start(instanceId, prefix, 6379);
    }

    private static ConfigurableApplicationContext start(String instanceId, String prefix, int redisPort) {
        return new SpringApplicationBuilder(App.class).web(WebApplicationType.SERVLET).properties(
                "server.port=0",
                "spring.datasource.url=jdbc:h2:mem:two-" + System.nanoTime(),
                "spring.data.redis.host=localhost",
                "spring.data.redis.port=" + redisPort,
                "spring.data.redis.timeout=2s",
                "spring.data.redis.connect-timeout=2s",
                "simplix.stream.event-source.enabled=true",
                "simplix.stream.instance-id=" + instanceId,
                "simplix.stream.distributed.broker=REDIS",
                "simplix.stream.distributed.pubsub.channel-prefix=" + prefix).run();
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
    @DisplayName("an instance starts while Redis cannot be reached, serves its own sessions, and receives once Redis is back")
    void instanceStartsWithoutRedisAndJoinsLater() throws Exception {
        String prefix = "test:gate:" + System.nanoTime() + ":";
        try (TcpGate gate = new TcpGate("localhost", 6379)) {
            // Nothing listens on the gate yet: for this instance Redis is down
            try (ConfigurableApplicationContext late = start("instance-late", prefix, gate.port())) {
                RedisSubscription subscription = late.getBean(RedisSubscription.class);
                assertThat(subscription.isSubscribed()).isFalse();
                assertThat(late.getBean(BroadcastService.class).isAvailable()).isFalse();

                // Its own session is served, and raising an event does not wait on Redis
                Recorder own = session(late, "session-late");
                long started = System.nanoTime();
                raise(late, new Call("c-own", Urgency.NORMAL));
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1000);
                assertThat(own.written).hasSize(1);

                // Redis comes back: the instance subscribes by itself and receives the other instance's event
                gate.open();
                await().atMost(20, TimeUnit.SECONDS).until(subscription::isSubscribed);
                try (ConfigurableApplicationContext other = start("instance-other", prefix)) {
                    await().atMost(10, TimeUnit.SECONDS)
                            .until(() -> other.getBean(RedisSubscription.class).isSubscribed());
                    raise(other, new Call("c-other", Urgency.URGENT));
                    await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(own.written).hasSize(2));
                    assertThat(own.written.get(1)).contains("c-other");
                }
            }
        }
    }
}
