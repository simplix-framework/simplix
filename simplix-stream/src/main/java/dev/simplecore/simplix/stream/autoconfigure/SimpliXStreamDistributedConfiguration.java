package dev.simplecore.simplix.stream.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.simplecore.simplix.stream.config.StreamProperties;
import dev.simplecore.simplix.stream.core.broadcast.BroadcastService;
import dev.simplecore.simplix.stream.core.broadcast.SubscriberLookup;
import dev.simplecore.simplix.stream.infrastructure.distributed.NatsBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.distributed.NatsLeaderElection;
import dev.simplecore.simplix.stream.infrastructure.distributed.RedisBroadcaster;
import dev.simplecore.simplix.stream.infrastructure.distributed.RedisLeaderElection;
import dev.simplecore.simplix.stream.infrastructure.local.LocalBroadcaster;
import io.nats.client.Connection;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Auto-configuration of the broadcaster: how data reaches the sessions of the other instances.
 * <p>
 * {@code simplix.stream.distributed.broker} chooses it, whatever {@code simplix.stream.mode}
 * says about where sessions are kept:
 * <ul>
 *   <li>{@code NONE} (default): every instance delivers to its own sessions only</li>
 *   <li>{@code REDIS}: Redis Pub/Sub broadcast and Redis leader election</li>
 *   <li>{@code NATS}: NATS broadcast and NATS key-value leader election</li>
 * </ul>
 * It is ordered after the Redis auto-configuration of Spring Boot and the messaging
 * auto-configuration, which supply the {@code StringRedisTemplate} and the NATS
 * {@code Connection}. A broker whose connection bean is missing fails the start.
 */
@Slf4j
@AutoConfiguration(afterName = {
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        "dev.simplecore.simplix.messaging.autoconfigure.MessagingAutoConfiguration"
})
@ConditionalOnProperty(name = "simplix.stream.enabled", havingValue = "true", matchIfMissing = true)
public class SimpliXStreamDistributedConfiguration {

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
                ObjectProvider<SubscriberLookup> subscriberLookups) {

            // The lookups are resolved when a message arrives: the scheduler's lookup needs
            // the scheduler manager, which needs this broadcaster.
            RedisBroadcaster broadcaster = RedisBroadcaster.resolvingLookupsOnReceipt(
                    redisTemplate, objectMapper, properties, streamInstanceId,
                    () -> subscriberLookups.orderedStream().toList());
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
         * Redis message listener container for Pub/Sub.
         */
        @Bean
        @ConditionalOnMissingBean(name = "streamRedisMessageListenerContainer")
        public RedisMessageListenerContainer streamRedisMessageListenerContainer(
                RedisConnectionFactory connectionFactory,
                RedisBroadcaster redisBroadcaster,
                ObjectMapper objectMapper,
                StreamProperties properties) {

            RedisMessageListenerContainer container = new RedisMessageListenerContainer();
            container.setConnectionFactory(connectionFactory);

            String channelPrefix = properties.getDistributed().getPubsub().getChannelPrefix();

            // Listener for broadcast messages
            MessageListenerAdapter broadcastListener = new MessageListenerAdapter(
                    new BroadcastMessageHandler(redisBroadcaster, objectMapper));
            broadcastListener.setDefaultListenerMethod("handleMessage");
            container.addMessageListener(broadcastListener, new PatternTopic(channelPrefix + "*"));

            log.info("Configured Redis message listener for channel pattern: {}*", channelPrefix);
            return container;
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
     * Handler for Redis broadcast messages.
     */
    @Slf4j
    public static class BroadcastMessageHandler {

        private final RedisBroadcaster broadcaster;
        private final ObjectMapper objectMapper;

        public BroadcastMessageHandler(RedisBroadcaster broadcaster, ObjectMapper objectMapper) {
            this.broadcaster = broadcaster;
            this.objectMapper = objectMapper;
        }

        public void handleMessage(String message, String channel) {
            try {
                if (channel.contains(":direct:")) {
                    // Direct message
                    RedisBroadcaster.DirectMessage directMessage =
                            objectMapper.readValue(message, RedisBroadcaster.DirectMessage.class);
                    broadcaster.handleDirectMessage(directMessage);
                } else {
                    // Broadcast message
                    RedisBroadcaster.BroadcastMessage broadcastMessage =
                            objectMapper.readValue(message, RedisBroadcaster.BroadcastMessage.class);
                    broadcaster.handleBroadcastMessage(broadcastMessage);
                }
            } catch (Exception e) {
                log.error("Error handling Redis message from channel {}: {}", channel, e.getMessage());
            }
        }
    }
}
