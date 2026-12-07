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

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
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
 * PostgreSQL LISTEN/NOTIFY implementation of BroadcastService.
 * <p>
 * Publishes messages with {@code pg_notify} for distribution across server instances. Each
 * server listens on the channels ({@link PostgresSubscription}) and delivers what arrives to
 * its own sessions.
 * <p>
 * A message between instances carries no session IDs: the receiving instance resolves its own
 * subscribers of the subscription key through the {@link SubscriberLookup}s. NOTIFY carries
 * fewer than 8000 bytes, so a longer message is not published.
 */
@Slf4j
public class PostgresBroadcaster implements BroadcastService, MessageSenderRegistry {

    /** The longest payload NOTIFY takes, in bytes of UTF-8. */
    public static final int MAX_PAYLOAD_BYTES = 7999;

    /** What the channel of direct messages adds to the channel of broadcasts. */
    public static final String DIRECT_SUFFIX = "_direct";

    private final DataSource dataSource;
    private final String channel;
    private final String directChannel;
    private final String instanceId;
    private final Supplier<List<SubscriberLookup>> subscriberLookups;
    private final Executor publisher;
    private final InstanceMessageCodec codec;

    private final Map<String, MessageSender> localSenders = new ConcurrentHashMap<>();
    private volatile BooleanSupplier subscribed = () -> false;

    private PostgresBroadcaster(
            DataSource dataSource,
            ObjectMapper objectMapper,
            String channel,
            String instanceId,
            Supplier<List<SubscriberLookup>> subscriberLookups,
            Executor publisher) {
        this.dataSource = dataSource;
        this.channel = channel;
        this.directChannel = channel + DIRECT_SUFFIX;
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
     * @param dataSource        the PostgreSQL database every instance connects to
     * @param subscriberLookups supplies the lookups of this instance's subscribers
     * @param publisher         runs the {@code pg_notify}, so the thread that raised the message
     *                          never waits on the database; a task it refuses is a message the
     *                          other instances do not receive
     * @return the broadcaster
     */
    public static PostgresBroadcaster resolvingLookupsOnReceipt(
            DataSource dataSource,
            ObjectMapper objectMapper,
            StreamProperties properties,
            String instanceId,
            Supplier<List<SubscriberLookup>> subscriberLookups,
            Executor publisher) {
        return new PostgresBroadcaster(dataSource, objectMapper,
                properties.getDistributed().getPostgres().getChannel(), instanceId, subscriberLookups,
                publisher);
    }

    /**
     * @return the channels an instance listens on: broadcasts, then direct messages
     */
    public List<String> channels() {
        return List.of(channel, directChannel);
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
        // 1. Deliver to local subscribers first (immediate, no database round-trip)
        int localDelivered = 0;
        for (String sessionId : sessionIds) {
            MessageSender sender = localSenders.get(sessionId);
            if (sender != null && sender.isActive()) {
                if (sender.send(message)) {
                    localDelivered++;
                }
            }
        }

        // 2. Notify the other instances. The message is encoded here, on the raising thread,
        // and sent by the publisher, so this thread never waits on the database.
        try {
            publish(channel, codec.encodeBroadcast(instanceId, key.toKeyString(), Set.of(), message));
            log.trace("Broadcast message: key={}, localDelivered={}, sessions={}",
                    key.toKeyString(), localDelivered, sessionIds.size());
        } catch (Exception e) {
            log.error("Failed to publish broadcast to PostgreSQL (local delivery already done: {}): {}",
                    localDelivered, key.toKeyString(), e);
        }
    }

    private void publish(String target, String messageJson) {
        int bytes = messageJson.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_PAYLOAD_BYTES) {
            log.error("Message not published to PostgreSQL, the other instances miss it: it is {} bytes and "
                    + "NOTIFY carries at most {}: channel={}", bytes, MAX_PAYLOAD_BYTES, target);
            return;
        }
        try {
            publisher.execute(() -> notify(target, messageJson));
        } catch (RejectedExecutionException e) {
            log.warn("Message not published to PostgreSQL, the publish queue is full: channel={}", target);
        }
    }

    private void notify(String target, String messageJson) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT pg_notify(?, ?)")) {
            statement.setString(1, target);
            statement.setString(2, messageJson);
            statement.execute();
            if (!connection.getAutoCommit()) {
                // NOTIFY is delivered when its transaction commits
                connection.commit();
            }
        } catch (SQLException | RuntimeException e) {
            log.warn("Message not published to PostgreSQL, the other instances miss it: channel={}, cause={}",
                    target, e.toString());
        }
    }

    @Override
    public boolean sendToSession(String sessionId, StreamMessage message) {
        // First try local delivery
        MessageSender sender = localSenders.get(sessionId);
        if (sender != null && sender.isActive()) {
            return sender.send(message);
        }

        // If not local, notify the other instances to deliver
        try {
            publish(directChannel, codec.encodeDirect(instanceId, sessionId, message));
            return true;
        } catch (Exception e) {
            log.error("Failed to send direct message via PostgreSQL: {}", sessionId, e);
            return false;
        }
    }

    /**
     * Handle a message of another instance as it arrived on a channel.
     *
     * @param target the channel the message arrived on
     * @param json   the message as {@link InstanceMessageCodec} encoded it
     */
    public void handleMessage(String target, String json) {
        try {
            if (directChannel.equals(target)) {
                handleDirectMessage(codec.decodeDirect(json));
            } else {
                handleBroadcastMessage(codec.decodeBroadcast(json));
            }
        } catch (Exception e) {
            log.error("Message of another instance not handled: channel={}", target, e);
        }
    }

    /**
     * Deliver a broadcast of another instance to this instance's own subscribers of its
     * subscription key, which the {@link SubscriberLookup}s name.
     *
     * @param broadcast the broadcast as it arrived
     */
    public void handleBroadcastMessage(InstanceMessageCodec.Broadcast broadcast) {
        // Skip messages from this instance (already delivered locally in broadcast())
        if (instanceId.equals(broadcast.sourceInstance())) {
            return;
        }

        SubscriptionKey key = SubscriptionKey.fromString(broadcast.subscriptionKey());
        Set<String> targetSessionIds = new HashSet<>();
        for (SubscriberLookup lookup : subscriberLookups.get()) {
            targetSessionIds.addAll(lookup.getSubscribers(key));
        }

        int delivered = 0;
        for (String sessionId : targetSessionIds) {
            MessageSender sender = localSenders.get(sessionId);
            if (sender != null && sender.isActive()) {
                if (sender.send(broadcast.message())) {
                    delivered++;
                }
            }
        }

        if (delivered > 0) {
            log.trace("Delivered broadcast message to {} local sessions for key: {}",
                    delivered, broadcast.subscriptionKey());
        }
    }

    /**
     * Deliver a direct message of another instance to its session, when this instance holds it.
     *
     * @param direct the direct message as it arrived
     */
    public void handleDirectMessage(InstanceMessageCodec.Direct direct) {
        // Skip messages from this instance
        if (instanceId.equals(direct.sourceInstance())) {
            return;
        }

        MessageSender sender = localSenders.get(direct.sessionId());
        if (sender != null && sender.isActive()) {
            sender.send(direct.message());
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
     * Nothing is connected here: the channels are listened on, and listened on again while
     * the database cannot be reached, by {@link PostgresSubscription}.
     */
    @Override
    public void initialize() {
        log.info("PostgreSQL broadcaster created (instance: {})", instanceId);
    }

    /**
     * Name what tells whether this instance listens on the channels of the other instances.
     * {@link #isAvailable()} answers with it; until it is named the answer is false.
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

        log.info("PostgreSQL broadcaster shutdown");
    }

    /**
     * Get the number of local senders.
     *
     * @return the count
     */
    public int getLocalSenderCount() {
        return localSenders.size();
    }
}
