package dev.simplecore.simplix.stream.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.simplecore.simplix.stream.config.StreamProperties;
import dev.simplecore.simplix.stream.core.broadcast.BroadcastService;
import dev.simplecore.simplix.stream.core.broadcast.SubscriberLookup;
import dev.simplecore.simplix.stream.core.enums.TransportType;
import dev.simplecore.simplix.stream.core.model.StreamSession;
import dev.simplecore.simplix.stream.core.session.SessionManager;
import dev.simplecore.simplix.stream.infrastructure.distributed.NatsBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.distributed.NatsLeaderElection;
import dev.simplecore.simplix.stream.infrastructure.distributed.PostgresBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.distributed.PostgresLeaderElection;
import dev.simplecore.simplix.stream.infrastructure.distributed.PostgresSubscription;
import dev.simplecore.simplix.stream.infrastructure.distributed.RedisBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.distributed.RedisLeaderElection;
import dev.simplecore.simplix.stream.infrastructure.distributed.RedisSubscription;
import dev.simplecore.simplix.stream.infrastructure.local.LocalBroadcaster;
import io.nats.client.Connection;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Auto-configuration of the broadcaster: how data reaches the sessions of the other instances.
 * <p>
 * {@code simplix.stream.distributed.broker} chooses it, whatever {@code simplix.stream.mode}
 * says about where sessions are kept:
 * <ul>
 *   <li>{@code NONE} (default): every instance delivers to its own sessions only</li>
 *   <li>{@code REDIS}: Redis Pub/Sub broadcast and Redis leader election</li>
 *   <li>{@code NATS}: NATS broadcast and NATS key-value leader election</li>
 *   <li>{@code POSTGRES}: PostgreSQL LISTEN/NOTIFY broadcast and advisory-lock leader election</li>
 * </ul>
 * It is ordered after the Redis and data source auto-configurations of Spring Boot and the
 * messaging auto-configuration, which supply the {@code StringRedisTemplate}, the
 * {@code DataSource} and the NATS {@code Connection}. A broker whose connection bean is missing
 * fails the start.
 */
@Slf4j
@AutoConfiguration(afterName = {
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        "dev.simplecore.simplix.messaging.autoconfigure.MessagingAutoConfiguration"
})
@ConditionalOnProperty(name = "simplix.stream.enabled", havingValue = "true", matchIfMissing = true)
public class SimpliXStreamDistributedConfiguration {

    /** Messages that wait for the publisher of a broker; beyond it a message is not published. */
    static final int PUBLISH_QUEUE_CAPACITY = 1000;

    @Value("${simplix.stream.instance-id:#{T(java.util.UUID).randomUUID().toString()}}")
    private String instanceId;

    /**
     * Generate a unique instance ID if not configured.
     */
    @Bean
    @ConditionalOnMissingBean(name = "streamInstanceId")
    public String streamInstanceId() {
        String id = instanceId != null ? instanceId : UUID.randomUUID().toString();
        log.info("Stream instance ID: {}", id);
        return id;
    }

    /**
     * Local broadcaster, used without a cross-server broker.
     * <p>
     * Activated when {@code simplix.stream.distributed.broker=NONE} (default), in
     * either mode. Each server delivers only to its own sessions.
     */
    @Bean
    @ConditionalOnProperty(name = "simplix.stream.distributed.broker", havingValue = "NONE", matchIfMissing = true)
    @ConditionalOnMissingBean(BroadcastService.class)
    public LocalBroadcaster localBroadcaster() {
        LocalBroadcaster broadcaster = new LocalBroadcaster();
        broadcaster.initialize();
        return broadcaster;
    }

    /**
     * Redis broker configuration.
     * <p>
     * Activated when {@code simplix.stream.distributed.broker=REDIS}. Provides leader
     * election and cross-server broadcasting via Redis Pub/Sub. The
     * {@code StringRedisTemplate} is required: without it the application does not start.
     */
    @Configuration
    @ConditionalOnClass(name = "org.springframework.data.redis.core.RedisTemplate")
    @ConditionalOnProperty(name = "simplix.stream.distributed.broker", havingValue = "REDIS")
    public static class RedisEnabledConfiguration {

        /**
         * Redis broadcaster bean.
         * <p>
         * Broadcasts data to all server instances via Redis Pub/Sub.
         * Injects all available SubscriberLookup beans so that the receiving
         * instance can resolve its own local subscribers for cross-instance delivery.
         */
        @Bean
        @Primary
        @ConditionalOnMissingBean(BroadcastService.class)
        public RedisBroadcaster redisBroadcaster(
                StringRedisTemplate redisTemplate,
                ObjectMapper objectMapper,
                StreamProperties properties,
                String streamInstanceId,
                ObjectProvider<SubscriberLookup> subscriberLookups,
                @Qualifier("streamRedisPublishExecutor") ExecutorService streamRedisPublishExecutor) {

            // The lookups are resolved when a message arrives: the scheduler's lookup needs
            // the scheduler manager, which needs this broadcaster.
            RedisBroadcaster broadcaster = RedisBroadcaster.resolvingLookupsOnReceipt(
                    redisTemplate, objectMapper, properties, streamInstanceId,
                    () -> subscriberLookups.orderedStream().toList(),
                    streamRedisPublishExecutor);
            broadcaster.initialize();
            log.info("Created Redis broadcaster for cross-server messaging");
            return broadcaster;
        }

        /**
         * Redis leader election bean.
         * <p>
         * Ensures only one server executes schedulers for each subscription key.
         */
        @Bean
        @ConditionalOnMissingBean
        public RedisLeaderElection redisLeaderElection(
                StringRedisTemplate redisTemplate,
                ScheduledExecutorService streamScheduledExecutor,
                String streamInstanceId,
                StreamProperties properties) {

            log.info("Created Redis leader election");
            return new RedisLeaderElection(
                    redisTemplate, streamScheduledExecutor, streamInstanceId, properties);
        }

        /**
         * The one thread that publishes to Redis, so the thread that raised a message never
         * waits on the broker. While Redis cannot be reached the queue fills, and what does not
         * fit is not published: the other instances miss those messages, this instance's own
         * sessions do not.
         */
        @Bean(destroyMethod = "shutdownNow")
        @ConditionalOnMissingBean(name = "streamRedisPublishExecutor")
        public ExecutorService streamRedisPublishExecutor() {
            return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(PUBLISH_QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, "stream-redis-publisher");
                        t.setDaemon(true);
                        return t;
                    });
        }

        /**
         * Redis message listener container for Pub/Sub. It is not started with the context:
         * {@link RedisSubscription} starts it, so an unreachable Redis does not stop the start.
         */
        @Bean
        @ConditionalOnMissingBean(name = "streamRedisMessageListenerContainer")
        public RedisMessageListenerContainer streamRedisMessageListenerContainer(
                RedisConnectionFactory connectionFactory,
                RedisBroadcaster redisBroadcaster,
                StreamProperties properties) {

            RedisMessageListenerContainer container = new RedisMessageListenerContainer() {
                @Override
                public boolean isAutoStartup() {
                    return false;
                }
            };
            container.setConnectionFactory(connectionFactory);

            String channelPrefix = properties.getDistributed().getPubsub().getChannelPrefix();

            // The listener reads the channel a message arrived on: an adapter would be handed
            // the subscribed pattern instead.
            BroadcastMessageHandler handler = new BroadcastMessageHandler(redisBroadcaster);
            MessageListener listener = (message, pattern) -> handler.handleMessage(
                    new String(message.getBody(), StandardCharsets.UTF_8),
                    new String(message.getChannel(), StandardCharsets.UTF_8));
            container.addMessageListener(listener, new PatternTopic(channelPrefix + "*"));

            log.info("Configured Redis message listener for channel pattern: {}*", channelPrefix);
            return container;
        }

        /**
         * Starts the subscription and keeps trying while Redis cannot be reached.
         */
        @Bean
        @ConditionalOnMissingBean
        public RedisSubscription streamRedisSubscription(
                @Qualifier("streamRedisMessageListenerContainer") RedisMessageListenerContainer container,
                RedisBroadcaster redisBroadcaster,
                ScheduledExecutorService streamScheduledExecutor) {
            RedisSubscription subscription = new RedisSubscription(container, streamScheduledExecutor);
            redisBroadcaster.subscriptionState(subscription::isSubscribed);
            return subscription;
        }
    }

    /**
     * NATS broker configuration. Activated when
     * {@code simplix.stream.distributed.broker=NATS}. The
     * {@code io.nats.client.Connection} bean is required: without it the application
     * does not start.
     *
     * <p>Provides leader election + cross-server broadcasting purely on NATS,
     * removing the runtime dependency on Redis.
     */
    @Configuration
    @ConditionalOnClass(name = "io.nats.client.Connection")
    @ConditionalOnProperty(name = "simplix.stream.distributed.broker", havingValue = "NATS")
    public static class NatsEnabledConfiguration {

        @Bean
        @Primary
        @ConditionalOnMissingBean(BroadcastService.class)
        public NatsBroadcaster natsBroadcaster(
                Connection connection,
                ObjectMapper objectMapper,
                StreamProperties properties,
                String streamInstanceId,
                ObjectProvider<SubscriberLookup> subscriberLookups) {

            NatsBroadcaster broadcaster = NatsBroadcaster.resolvingLookupsOnReceipt(
                    connection, objectMapper, properties, streamInstanceId,
                    () -> subscriberLookups.orderedStream().toList());
            broadcaster.initialize();
            log.info("Created NATS broadcaster for cross-server messaging");
            return broadcaster;
        }

        @Bean
        @ConditionalOnMissingBean
        public NatsLeaderElection natsLeaderElection(
                Connection connection,
                ScheduledExecutorService streamScheduledExecutor,
                String streamInstanceId,
                StreamProperties properties) {
            log.info("Created NATS leader election");
            return new NatsLeaderElection(
                    connection, streamScheduledExecutor, streamInstanceId, properties);
        }
    }

    /**
     * PostgreSQL broker configuration. Activated when
     * {@code simplix.stream.distributed.broker=POSTGRES}. The {@code DataSource} bean is
     * required, and it has to connect to PostgreSQL: without either the application does not
     * start.
     *
     * <p>Provides leader election + cross-server broadcasting on the database the application
     * already uses, with LISTEN/NOTIFY and advisory locks.
     */
    @Configuration
    @ConditionalOnClass(name = "org.postgresql.PGConnection")
    @ConditionalOnProperty(name = "simplix.stream.distributed.broker", havingValue = "POSTGRES")
    public static class PostgresEnabledConfiguration {

        private static final Pattern CHANNEL = Pattern.compile("[a-z_][a-z0-9_]{0,49}");

        @Bean
        @Primary
        @ConditionalOnMissingBean(BroadcastService.class)
        public PostgresBroadcaster postgresBroadcaster(
                DataSource dataSource,
                ObjectMapper objectMapper,
                StreamProperties properties,
                String streamInstanceId,
                ObjectProvider<SubscriberLookup> subscriberLookups,
                @Qualifier("streamPostgresPublishExecutor") ExecutorService streamPostgresPublishExecutor) {
            String channel = properties.getDistributed().getPostgres().getChannel();
            if (channel == null || !CHANNEL.matcher(channel).matches()) {
                // The name is written into LISTEN as it stands
                throw new IllegalStateException("simplix.stream.distributed.postgres.channel has to be lower-case "
                        + "letters, digits and underscores, starting with a letter or an underscore, at most 50 "
                        + "characters: " + channel);
            }
            PostgresBroadcaster broadcaster = PostgresBroadcaster.resolvingLookupsOnReceipt(
                    dataSource, objectMapper, properties, streamInstanceId,
                    () -> subscriberLookups.orderedStream().toList(),
                    streamPostgresPublishExecutor);
            broadcaster.initialize();
            log.info("Created PostgreSQL broadcaster for cross-server messaging");
            return broadcaster;
        }

        @Bean
        @ConditionalOnMissingBean
        public PostgresLeaderElection postgresLeaderElection(
                DataSource dataSource,
                ScheduledExecutorService streamScheduledExecutor,
                String streamInstanceId,
                StreamProperties properties) {
            log.info("Created PostgreSQL leader election");
            return new PostgresLeaderElection(
                    dataSource, streamScheduledExecutor, streamInstanceId, properties);
        }

        /**
         * The one thread that runs {@code pg_notify}, so the thread that raised a message never
         * waits on the database. While the database cannot be reached the queue fills, and what
         * does not fit is not published: the other instances miss those messages, this
         * instance's own sessions do not.
         */
        @Bean(destroyMethod = "shutdownNow")
        @ConditionalOnMissingBean(name = "streamPostgresPublishExecutor")
        public ExecutorService streamPostgresPublishExecutor() {
            return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(PUBLISH_QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, "stream-postgres-publisher");
                        t.setDaemon(true);
                        return t;
                    });
        }

        /**
         * Listens on the channels and keeps trying while the database cannot be reached.
         * <p>
         * What the other instances published while it did not listen is lost, and the clients
         * of this instance still show what they had. Once it listens again the SSE sessions of
         * this instance are therefore closed, on the module's scheduled executor so that the
         * listening thread goes on reading: a client connects again and reads its data again.
         */
        @Bean
        @ConditionalOnMissingBean
        public PostgresSubscription streamPostgresSubscription(
                DataSource dataSource,
                PostgresBroadcaster postgresBroadcaster,
                SessionManager sessionManager,
                ScheduledExecutorService streamScheduledExecutor) {
            PostgresSubscription subscription = new PostgresSubscription(
                    dataSource, postgresBroadcaster.channels(), postgresBroadcaster::handleMessage,
                    () -> streamScheduledExecutor.execute(() -> closeSseSessions(sessionManager)));
            postgresBroadcaster.subscriptionState(subscription::isSubscribed);
            return subscription;
        }

        /**
         * Terminate the SSE sessions this instance holds. A WebSocket session is left as it is:
         * terminating it in the {@code SessionManager} does not close its socket.
         */
        static void closeSseSessions(SessionManager sessionManager) {
            int closed = 0;
            for (StreamSession session : List.copyOf(sessionManager.getAllSessions())) {
                if (session.getTransportType() != TransportType.SSE) {
                    continue;
                }
                try {
                    sessionManager.terminateSession(session.getId());
                    closed++;
                } catch (RuntimeException e) {
                    log.warn("SSE session {} not closed after listening again: {}", session.getId(), e.toString());
                }
            }
            log.info("Listening on the PostgreSQL channels again after an interruption: closed {} SSE session(s) "
                    + "so that their clients connect again and read their data again", closed);
        }
    }

    /**
     * Hands a message that arrived on a Redis channel to the broadcaster.
     */
    public static class BroadcastMessageHandler {

        private final RedisBroadcaster broadcaster;

        public BroadcastMessageHandler(RedisBroadcaster broadcaster) {
            this.broadcaster = broadcaster;
        }

        /**
         * @param message the message as the sending instance encoded it
         * @param channel the channel it arrived on
         */
        public void handleMessage(String message, String channel) {
            broadcaster.handleMessage(channel, message);
        }
    }
}
