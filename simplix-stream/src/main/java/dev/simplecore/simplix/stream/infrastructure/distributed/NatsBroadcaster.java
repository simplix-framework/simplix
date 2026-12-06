package dev.simplecore.simplix.stream.infrastructure.distributed;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.simplecore.simplix.stream.config.StreamProperties;
import dev.simplecore.simplix.stream.core.broadcast.BroadcastService;
import dev.simplecore.simplix.stream.core.broadcast.MessageSender;
import dev.simplecore.simplix.stream.core.broadcast.MessageSenderRegistry;
import dev.simplecore.simplix.stream.core.broadcast.SubscriberLookup;
import dev.simplecore.simplix.stream.core.model.StreamMessage;
import dev.simplecore.simplix.stream.core.model.SubscriptionKey;
import io.nats.client.Connection;
import io.nats.client.Dispatcher;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * NATS core pub/sub implementation of {@link BroadcastService}.
 *
 * <p>Functionally equivalent to {@code RedisBroadcaster}: every instance
 * publishes broadcast/direct messages to fixed NATS subjects derived from
 * {@code subjectPrefix}, and every other
 * instance receives the messages and resolves its own local subscribers via
 * {@link SubscriberLookup}. Self-messages are filtered out by comparing the
 * {@code sourceInstance} field.
 *
 * <p>Two subjects are used:
 * <ul>
 *   <li>{@code <subjectPrefix><broadcastSegment>} — keyed broadcast messages</li>
 *   <li>{@code <subjectPrefix><directSegment>} — direct messages with target session ID in the body</li>
 * </ul>
 */
@Slf4j
public class NatsBroadcaster implements BroadcastService, MessageSenderRegistry {

    private final Connection connection;
    private final ObjectMapper objectMapper;
    private final String broadcastSubject;
    private final String directSubject;
    private final String instanceId;
    private final Supplier<List<SubscriberLookup>> subscriberLookups;
    private final InstanceMessageCodec codec;

    private final Map<String, MessageSender> localSenders = new ConcurrentHashMap<>();
    private volatile boolean available = false;
    private Dispatcher dispatcher;

    public NatsBroadcaster(
            Connection connection,
            ObjectMapper objectMapper,
            StreamProperties properties,
            String instanceId,
            List<SubscriberLookup> subscriberLookups) {
        this(connection, objectMapper, properties.getDistributed().getNats(), instanceId,
                fixed(subscriberLookups));
    }

    private NatsBroadcaster(
            Connection connection,
            ObjectMapper objectMapper,
            StreamProperties.NatsConfig natsConfig,
            String instanceId,
            Supplier<List<SubscriberLookup>> subscriberLookups) {
        this.connection = connection;
        this.objectMapper = objectMapper;
        this.broadcastSubject = natsConfig.getSubjectPrefix() + natsConfig.getBroadcastSubjectSegment();
        this.directSubject = natsConfig.getSubjectPrefix() + natsConfig.getDirectSubjectSegment();
        this.instanceId = instanceId;
        this.subscriberLookups = subscriberLookups;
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
     * @return the broadcaster
     */
    public static NatsBroadcaster resolvingLookupsOnReceipt(
            Connection connection,
            ObjectMapper objectMapper,
            StreamProperties properties,
            String instanceId,
            Supplier<List<SubscriberLookup>> subscriberLookups) {
        return new NatsBroadcaster(connection, objectMapper, properties.getDistributed().getNats(),
                instanceId, subscriberLookups);
    }

    private static Supplier<List<SubscriberLookup>> fixed(List<SubscriberLookup> subscriberLookups) {
        List<SubscriberLookup> lookups = subscriberLookups != null ? subscriberLookups : List.of();
        return () -> lookups;
    }

    @Override
    public void registerSender(String sessionId, MessageSender sender) {
        localSenders.put(sessionId, sender);
        log.debug("Local sender registered for session: {}", sessionId);
    }

    @Override
    public void unregisterSender(String sessionId) {
        localSenders.remove(sessionId);
        log.debug("Local sender unregistered for session: {}", sessionId);
    }

    @Override
    public void broadcast(SubscriptionKey key, StreamMessage message, Set<String> sessionIds) {
        int localDelivered = 0;
        for (String sessionId : sessionIds) {
            MessageSender sender = localSenders.get(sessionId);
            if (sender != null && sender.isActive() && sender.send(message)) {
                localDelivered++;
            }
        }

        try {
            connection.publish(broadcastSubject,
                    codec.encodeBroadcast(instanceId, key.toKeyString(), sessionIds, message)
                            .getBytes(StandardCharsets.UTF_8));

            log.trace("Broadcast message: subject={}, localDelivered={}, sessions={}",
                    broadcastSubject, localDelivered, sessionIds.size());
        } catch (Exception e) {
            log.error("Failed to publish broadcast to NATS (local delivery already done: {}): {}",
                    localDelivered, key.toKeyString(), e);
        }
    }

    @Override
    public boolean sendToSession(String sessionId, StreamMessage message) {
        MessageSender sender = localSenders.get(sessionId);
        if (sender != null && sender.isActive()) {
            return sender.send(message);
        }

        try {
            connection.publish(directSubject,
                    codec.encodeDirect(instanceId, sessionId, message).getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            log.error("Failed to send direct message via NATS: {}", sessionId, e);
            return false;
        }
    }

    void handleBroadcastMessage(BroadcastMessage broadcastMessage) {
        if (instanceId.equals(broadcastMessage.sourceInstance())) {
            return;
        }

        StreamMessage message = broadcastMessage.message();
        Set<String> targetSessionIds = resolveLocalSubscribers(broadcastMessage);
        int delivered = 0;

        for (String sessionId : targetSessionIds) {
            MessageSender sender = localSenders.get(sessionId);
            if (sender != null && sender.isActive() && sender.send(message)) {
                delivered++;
            }
        }

        if (delivered > 0) {
            log.trace("Delivered broadcast message to {} local sessions for key: {}",
                    delivered, broadcastMessage.subscriptionKey());
        }
    }

    void handleDirectMessage(DirectMessage directMessage) {
        if (instanceId.equals(directMessage.sourceInstance())) {
            return;
        }
        MessageSender sender = localSenders.get(directMessage.sessionId());
        if (sender != null && sender.isActive()) {
            sender.send(directMessage.message());
        }
    }

    private Set<String> resolveLocalSubscribers(BroadcastMessage broadcastMessage) {
        List<SubscriberLookup> lookups = subscriberLookups.get();
        if (lookups.isEmpty()) {
            return broadcastMessage.sessionIds();
        }
        SubscriptionKey key = SubscriptionKey.fromString(broadcastMessage.subscriptionKey());
        Set<String> resolved = new HashSet<>();
        for (SubscriberLookup lookup : lookups) {
            resolved.addAll(lookup.getSubscribers(key));
        }
        return resolved;
    }

    @Override
    public boolean reachesOtherInstances() {
        return true;
    }

    @Override
    public boolean isAvailable() {
        return available;
    }

    @Override
    public void initialize() {
        try {
            this.dispatcher = connection.createDispatcher();
            dispatcher.subscribe(broadcastSubject, msg -> {
                try {
                    InstanceMessageCodec.Broadcast received = codec.decodeBroadcast(
                            new String(msg.getData(), StandardCharsets.UTF_8));
                    handleBroadcastMessage(new BroadcastMessage(received.sourceInstance(),
                            received.subscriptionKey(), received.sessionIds(), received.message()));
                } catch (Exception e) {
                    log.error("Error handling NATS broadcast message: {}", e.getMessage());
                }
            });
            dispatcher.subscribe(directSubject, msg -> {
                try {
                    InstanceMessageCodec.Direct received = codec.decodeDirect(
                            new String(msg.getData(), StandardCharsets.UTF_8));
                    handleDirectMessage(new DirectMessage(received.sourceInstance(),
                            received.sessionId(), received.message()));
                } catch (Exception e) {
                    log.error("Error handling NATS direct message: {}", e.getMessage());
                }
            });
            available = true;
            log.info("NATS broadcaster initialized [instance={}, broadcastSubject={}, directSubject={}]",
                    instanceId, broadcastSubject, directSubject);
        } catch (Exception e) {
            log.error("Failed to initialize NATS broadcaster", e);
            available = false;
        }
    }

    @Override
    public void shutdown() {
        available = false;
        if (dispatcher != null) {
            try {
                connection.closeDispatcher(dispatcher);
            } catch (Exception e) {
                log.warn("Error closing NATS dispatcher: {}", e.getMessage());
            }
        }
        localSenders.values().forEach(sender -> {
            try {
                sender.close();
            } catch (Exception e) {
                log.warn("Error closing sender: {}", e.getMessage());
            }
        });
        localSenders.clear();
        log.info("NATS broadcaster shutdown");
    }

    public int getLocalSenderCount() {
        return localSenders.size();
    }

    /** Broadcast message wrapper for NATS Pub/Sub. */
    public record BroadcastMessage(
            String sourceInstance,
            String subscriptionKey,
            Set<String> sessionIds,
            StreamMessage message
    ) {
    }

    /** Direct message wrapper for NATS Pub/Sub. */
    public record DirectMessage(
            String sourceInstance,
            String sessionId,
            StreamMessage message
    ) {
    }
}
