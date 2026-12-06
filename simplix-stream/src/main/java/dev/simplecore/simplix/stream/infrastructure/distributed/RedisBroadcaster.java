package dev.simplecore.simplix.stream.infrastructure.distributed;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.simplecore.simplix.stream.config.StreamProperties;
import dev.simplecore.simplix.stream.core.broadcast.BroadcastService;
import dev.simplecore.simplix.stream.core.broadcast.MessageSender;
import dev.simplecore.simplix.stream.core.broadcast.MessageSenderRegistry;
import dev.simplecore.simplix.stream.core.broadcast.SubscriberLookup;
import dev.simplecore.simplix.stream.core.model.StreamMessage;
import dev.simplecore.simplix.stream.core.model.SubscriptionKey;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Redis Pub/Sub implementation of BroadcastService.
 * <p>
 * Publishes messages to Redis channels for distribution across server instances.
 * Each server subscribes to channels and delivers messages to local sessions.
 */
@Slf4j
public class RedisBroadcaster implements BroadcastService, MessageSenderRegistry {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final String channelPrefix;
    private final String instanceId;
    private final Supplier<List<SubscriberLookup>> subscriberLookups;
    private final Executor publisher;
    private final InstanceMessageCodec codec;

    private final Map<String, MessageSender> localSenders = new ConcurrentHashMap<>();
    private volatile BooleanSupplier subscribed = () -> false;

    /**
     * @deprecated Use constructor with subscriberLookups parameter for distributed mode.
     */
    @Deprecated
    public RedisBroadcaster(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            StreamProperties properties,
            String instanceId) {
        this(redisTemplate, objectMapper, properties, instanceId, List.of());
    }

    public RedisBroadcaster(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            StreamProperties properties,
            String instanceId,
            List<SubscriberLookup> subscriberLookups) {
        this(redisTemplate, objectMapper, properties.getDistributed().getPubsub().getChannelPrefix(),
                instanceId, fixed(subscriberLookups), Runnable::run);
    }

    private RedisBroadcaster(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            String channelPrefix,
            String instanceId,
            Supplier<List<SubscriberLookup>> subscriberLookups,
            Executor publisher) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.channelPrefix = channelPrefix;
        this.instanceId = instanceId;
        this.subscriberLookups = subscriberLookups;
        this.publisher = publisher;
        this.codec = new InstanceMessageCodec(objectMapper);
    }

    /**
     * Create a broadcaster that asks for the subscriber lookups each time a message
     * arrives from another instance, not when it is built.
     * <p>
     * The lookups depend on beans that themselves need the broadcaster (the scheduler
     * manager), so the auto-configuration cannot hand them over as a ready list.
     *
     * @param subscriberLookups supplies the lookups of this instance's subscribers
     * @param publisher         runs the publish to Redis, so the thread that raised the message
     *                          never waits on the broker; a task it refuses is a message the
     *                          other instances do not receive
     * @return the broadcaster
     */
    public static RedisBroadcaster resolvingLookupsOnReceipt(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            StreamProperties properties,
            String instanceId,
            Supplier<List<SubscriberLookup>> subscriberLookups,
            Executor publisher) {
        return new RedisBroadcaster(redisTemplate, objectMapper,
                properties.getDistributed().getPubsub().getChannelPrefix(), instanceId, subscriberLookups,
                publisher);
    }

    private static Supplier<List<SubscriberLookup>> fixed(List<SubscriberLookup> subscriberLookups) {
        List<SubscriberLookup> lookups = subscriberLookups != null ? subscriberLookups : List.of();
        return () -> lookups;
    }

    /**
     * Register a local message sender for a session.
     *
     * @param sessionId the session ID
     * @param sender    the message sender
     */
    @Override
    public void registerSender(String sessionId, MessageSender sender) {
        localSenders.put(sessionId, sender);
        log.debug("Local sender registered for session: {}", sessionId);
    }

    /**
     * Unregister a local message sender.
     *
     * @param sessionId the session ID
     */
    @Override
    public void unregisterSender(String sessionId) {
        localSenders.remove(sessionId);
        log.debug("Local sender unregistered for session: {}", sessionId);
    }

    @Override
    public void broadcast(SubscriptionKey key, StreamMessage message, Set<String> sessionIds) {
        // 1. Deliver to local subscribers first (immediate, no Redis round-trip)
        int localDelivered = 0;
        for (String sessionId : sessionIds) {
            MessageSender sender = localSenders.get(sessionId);
            if (sender != null && sender.isActive()) {
                if (sender.send(message)) {
                    localDelivered++;
                }
            }
        }

        // 2. Publish to Redis Pub/Sub for other instances. The message is encoded here, on the
        // raising thread, and sent by the publisher, so this thread never waits on the broker.
        try {
            String channel = channelPrefix + key.toKeyString();
            String messageJson = codec.encodeBroadcast(instanceId, key.toKeyString(), sessionIds, message);
            publish(channel, messageJson);
            log.trace("Broadcast message: channel={}, localDelivered={}, sessions={}",
                    channel, localDelivered, sessionIds.size());
        } catch (Exception e) {
            log.error("Failed to publish broadcast to Redis (local delivery already done: {}): {}",
                    localDelivered, key.toKeyString(), e);
        }
    }

    private void publish(String channel, String messageJson) {
        try {
            publisher.execute(() -> {
                try {
                    redisTemplate.convertAndSend(channel, messageJson);
                } catch (RuntimeException e) {
                    log.warn("Message not published to Redis, the other instances miss it: channel={}, cause={}",
                            channel, e.toString());
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("Message not published to Redis, the publish queue is full: channel={}", channel);
        }
    }

    @Override
    public boolean sendToSession(String sessionId, StreamMessage message) {
        // First try local delivery
        MessageSender sender = localSenders.get(sessionId);
        if (sender != null && sender.isActive()) {
            return sender.send(message);
        }

        // If not local, publish to Redis for other instances to deliver
        try {
            String channel = channelPrefix + "direct:" + sessionId;
            publish(channel, codec.encodeDirect(instanceId, sessionId, message));
            return true;
        } catch (Exception e) {
            log.error("Failed to send direct message via Redis: {}", sessionId, e);
            return false;
        }
    }

    /**
     * Handle a message of another instance as it arrived on a channel.
     *
     * @param channel the channel the message arrived on
     * @param json    the message as {@link InstanceMessageCodec} encoded it
     */
    public void handleMessage(String channel, String json) {
        try {
            if (channel.startsWith(channelPrefix + "direct:")) {
                InstanceMessageCodec.Direct direct = codec.decodeDirect(json);
                handleDirectMessage(new DirectMessage(direct.sourceInstance(), direct.sessionId(), direct.message()));
            } else {
                InstanceMessageCodec.Broadcast broadcast = codec.decodeBroadcast(json);
                handleBroadcastMessage(new BroadcastMessage(broadcast.sourceInstance(),
                        broadcast.subscriptionKey(), broadcast.sessionIds(), broadcast.message()));
            }
        } catch (Exception e) {
            log.error("Message of another instance not handled: channel={}", channel, e);
        }
    }

    /**
     * Handle a broadcast message received from Redis.
     * <p>
     * When subscriber lookups are configured (distributed mode), this method resolves
     * the receiving instance's own local subscribers for the subscription key, instead
     * of relying on the originating instance's session IDs. This ensures that all
     * instances deliver messages to their locally connected SSE/WebSocket clients.
     *
     * @param broadcastMessage the broadcast message
     */
    public void handleBroadcastMessage(BroadcastMessage broadcastMessage) {
        // Skip messages from this instance (already delivered locally in broadcast())
        if (instanceId.equals(broadcastMessage.sourceInstance())) {
            return;
        }

        StreamMessage message = broadcastMessage.message();
        int delivered = 0;

        // Resolve local subscribers via SubscriberLookup (event + scheduler registries)
        Set<String> targetSessionIds = resolveLocalSubscribers(broadcastMessage);

        for (String sessionId : targetSessionIds) {
            MessageSender sender = localSenders.get(sessionId);
            if (sender != null && sender.isActive()) {
                if (sender.send(message)) {
                    delivered++;
                }
            }
        }

        if (delivered > 0) {
            log.trace("Delivered broadcast message to {} local sessions for key: {}",
                    delivered, broadcastMessage.subscriptionKey());
        }
    }

    /**
     * Resolve the target session IDs for a received broadcast message.
     * <p>
     * If subscriber lookups are available, queries this instance's own registries
     * to find local subscribers for the subscription key. Falls back to the
     * originating instance's session IDs when no lookups are configured.
     */
    private Set<String> resolveLocalSubscribers(BroadcastMessage broadcastMessage) {
        List<SubscriberLookup> lookups = subscriberLookups.get();
        if (lookups.isEmpty()) {
            // Fallback: use session IDs from the originating instance
            return broadcastMessage.sessionIds();
        }

        SubscriptionKey key = SubscriptionKey.fromString(broadcastMessage.subscriptionKey());
        Set<String> resolved = new HashSet<>();

        for (SubscriberLookup lookup : lookups) {
            resolved.addAll(lookup.getSubscribers(key));
        }

        return resolved;
    }

    /**
     * Handle a direct message received from Redis.
     *
     * @param directMessage the direct message
     */
    public void handleDirectMessage(DirectMessage directMessage) {
        // Skip messages from this instance
        if (instanceId.equals(directMessage.sourceInstance())) {
            return;
        }

        MessageSender sender = localSenders.get(directMessage.sessionId());
        if (sender != null && sender.isActive()) {
            sender.send(directMessage.message());
        }
    }

    @Override
    public boolean reachesOtherInstances() {
        return true;
    }

    @Override
    public boolean isAvailable() {
        return subscribed.getAsBoolean();
    }

    /**
     * Nothing is connected here: the subscription to the channels is started, and started
     * again while Redis cannot be reached, by {@link RedisSubscription}.
     */
    @Override
    public void initialize() {
        log.info("Redis broadcaster created (instance: {})", instanceId);
    }

    /**
     * Name what tells whether this instance is subscribed to the channels of the other
     * instances. {@link #isAvailable()} answers with it; until it is named the answer is false.
     *
     * @param subscribed true while the subscription stands
     */
    public void subscriptionState(BooleanSupplier subscribed) {
        this.subscribed = subscribed;
    }

    @Override
    public void shutdown() {
        subscribed = () -> false;

        // Close all local senders
        localSenders.values().forEach(sender -> {
            try {
                sender.close();
            } catch (Exception e) {
                log.warn("Error closing sender: {}", e.getMessage());
            }
        });
        localSenders.clear();

        log.info("Redis broadcaster shutdown");
    }

    /**
     * Get the number of local senders.
     *
     * @return the count
     */
    public int getLocalSenderCount() {
        return localSenders.size();
    }

    /**
     * Broadcast message wrapper for Redis Pub/Sub.
     */
    public record BroadcastMessage(
            String sourceInstance,
            String subscriptionKey,
            Set<String> sessionIds,
            StreamMessage message
    ) {
    }

    /**
     * Direct message wrapper for Redis Pub/Sub.
     */
    public record DirectMessage(
            String sourceInstance,
            String sessionId,
            StreamMessage message
    ) {
    }
}
