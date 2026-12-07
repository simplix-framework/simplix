package dev.simplecore.simplix.stream.autoconfigure.wiring;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.simplecore.simplix.stream.core.broadcast.BroadcastService;
import dev.simplecore.simplix.stream.core.broadcast.MessageSenderRegistry;
import dev.simplecore.simplix.stream.core.session.SessionRegistry;
import dev.simplecore.simplix.stream.infrastructure.distributed.NatsBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.distributed.RedisBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.local.LocalBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.local.LocalSessionRegistry;
import dev.simplecore.simplix.stream.persistence.service.DbSessionRegistry;
import dev.simplecore.simplix.stream.transport.sse.SseStreamController;
import io.nats.client.Connection;
import io.nats.client.Dispatcher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.SubscriptionListener;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Starts an application context for each combination of session mode and broker, the way an
 * application does. The Redis connection factory and the NATS connection are stand-ins: what
 * is under test is the wiring, not the round trip through a broker.
 */
@DisplayName("Stream wiring in an application context")
class DistributedBrokerWiringTest {

    @Configuration
    @EnableAutoConfiguration
    @EntityScan(basePackages = {
            "dev.simplecore.simplix.stream.persistence.entity",
            "dev.simplecore.simplix.stream.admin.command"})
    static class App {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().registerModule(new JavaTimeModule());
        }
    }

    /**
     * A Redis connection factory whose connection confirms a pattern subscription and then
     * holds the subscribing thread, as a real connection does until it is closed.
     */
    @Configuration
    static class RedisStandIn {
        private final CountDownLatch closed = new CountDownLatch(1);

        @Bean
        RedisConnectionFactory redisConnectionFactory() {
            RedisConnection connection = mock(RedisConnection.class, RETURNS_DEEP_STUBS);
            doAnswer(invocation -> {
                MessageListener listener = invocation.getArgument(0);
                byte[] pattern = invocation.getArgument(1);
                if (listener instanceof SubscriptionListener subscriptionListener) {
                    subscriptionListener.onPatternSubscribed(pattern, 1);
                }
                closed.await();
                return null;
            }).when(connection).pSubscribe(any(MessageListener.class), any(byte[].class));
            RedisConnectionFactory factory = mock(RedisConnectionFactory.class);
            when(factory.getConnection()).thenReturn(connection);
            return factory;
        }

        @PreDestroy
        void close() {
            closed.countDown();
        }
    }

    @Configuration
    static class NatsStandIn {
        @Bean
        Connection natsConnection() {
            Connection connection = mock(Connection.class);
            when(connection.createDispatcher()).thenReturn(mock(Dispatcher.class));
            return connection;
        }
    }

    private static ConfigurableApplicationContext start(Class<?>[] sources, String... properties) {
        String[] base = {
                "server.port=0",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "spring.datasource.url=jdbc:h2:mem:wiring-" + System.nanoTime(),
                "simplix.stream.event-source.enabled=true"};
        String[] all = new String[base.length + properties.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(properties, 0, all, base.length, properties.length);
        return new SpringApplicationBuilder(sources).web(WebApplicationType.SERVLET).properties(all).run();
    }

    @Test
    @DisplayName("local mode without a broker delivers through the local broadcaster")
    void localWithoutBroker() {
        try (ConfigurableApplicationContext context = start(new Class<?>[]{App.class})) {
            assertThat(context.getBean(BroadcastService.class)).isInstanceOf(LocalBroadcaster.class);
            assertThat(context.getBean(SessionRegistry.class)).isInstanceOf(LocalSessionRegistry.class);
            assertThat(context.getBean(BroadcastService.class).reachesOtherInstances()).isFalse();
            assertThat(context.getBean(SseStreamController.class)).isNotNull();
        }
    }

    @Test
    @DisplayName("local mode with the Redis broker keeps sessions in memory and broadcasts through Redis")
    void localWithRedis() {
        try (ConfigurableApplicationContext context = start(new Class<?>[]{App.class, RedisStandIn.class},
                "simplix.stream.distributed.broker=REDIS")) {
            BroadcastService broadcaster = context.getBean(BroadcastService.class);
            assertThat(broadcaster).isInstanceOf(RedisBroadcaster.class);
            assertThat(broadcaster.reachesOtherInstances()).isTrue();
            assertThat(context.getBean(SessionRegistry.class)).isInstanceOf(LocalSessionRegistry.class);
            // The transports register a session's sender on the broadcaster in use
            assertThat(context.getBean(MessageSenderRegistry.class)).isSameAs(broadcaster);
            assertThat(context.getBean(SseStreamController.class)).isNotNull();
        }
    }

    @Test
    @DisplayName("local mode with the NATS broker broadcasts through NATS")
    void localWithNats() {
        try (ConfigurableApplicationContext context = start(new Class<?>[]{App.class, NatsStandIn.class},
                "simplix.stream.distributed.broker=NATS")) {
            BroadcastService broadcaster = context.getBean(BroadcastService.class);
            assertThat(broadcaster).isInstanceOf(NatsBroadcaster.class);
            assertThat(context.getBean(MessageSenderRegistry.class)).isSameAs(broadcaster);
        }
    }

    @Test
    @DisplayName("distributed mode without a broker keeps sessions in the database")
    void distributedWithoutBroker() {
        try (ConfigurableApplicationContext context = start(new Class<?>[]{App.class},
                "simplix.stream.mode=distributed",
                "simplix.stream.persistence.enabled=true")) {
            assertThat(context.getBean(SessionRegistry.class)).isInstanceOf(DbSessionRegistry.class);
            assertThat(context.getBean(BroadcastService.class)).isInstanceOf(LocalBroadcaster.class);
        }
    }

    @Test
    @DisplayName("distributed mode with the Redis broker starts")
    void distributedWithRedis() {
        try (ConfigurableApplicationContext context = start(new Class<?>[]{App.class, RedisStandIn.class},
                "simplix.stream.mode=distributed",
                "simplix.stream.persistence.enabled=true",
                "simplix.stream.distributed.broker=REDIS")) {
            assertThat(context.getBean(SessionRegistry.class)).isInstanceOf(DbSessionRegistry.class);
            assertThat(context.getBean(BroadcastService.class)).isInstanceOf(RedisBroadcaster.class);
        }
    }

    @Test
    @DisplayName("the NATS broker without a NATS connection refuses to start and names the bean")
    void natsWithoutConnection() {
        assertThatThrownBy(() -> start(new Class<?>[]{App.class},
                "simplix.stream.distributed.broker=NATS"))
                .hasRootCauseInstanceOf(NoSuchBeanDefinitionException.class)
                .rootCause().hasMessageContaining("io.nats.client.Connection");
    }

    @Test
    @DisplayName("the PostgreSQL broker on a database that is not PostgreSQL refuses to start and says so")
    void postgresOnAnotherDatabase() {
        assertThatThrownBy(() -> start(new Class<?>[]{App.class},
                "simplix.stream.distributed.broker=POSTGRES"))
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause().hasMessageContaining("needs a PostgreSQL DataSource").hasMessageContaining("H2");
    }

    @Test
    @DisplayName("the PostgreSQL broker refuses a channel that is not a plain identifier")
    void postgresChannelName() {
        assertThatThrownBy(() -> start(new Class<?>[]{App.class},
                "simplix.stream.distributed.broker=POSTGRES",
                "simplix.stream.distributed.postgres.channel=stream; DROP"))
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .rootCause().hasMessageContaining("simplix.stream.distributed.postgres.channel");
    }
}
