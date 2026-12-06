package dev.simplecore.simplix.stream.infrastructure.distributed;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.simplecore.simplix.core.event.Event;
import dev.simplecore.simplix.stream.autoconfigure.SimpliXStreamDistributedConfiguration.BroadcastMessageHandler;
import dev.simplecore.simplix.stream.config.StreamProperties;
import dev.simplecore.simplix.stream.core.broadcast.MessageSender;
import dev.simplecore.simplix.stream.core.model.StreamMessage;
import dev.simplecore.simplix.stream.core.model.SubscriptionKey;
import dev.simplecore.simplix.stream.eventsource.EventStreamHandler;
import dev.simplecore.simplix.stream.eventsource.EventSubscriberRegistry;
import dev.simplecore.simplix.stream.eventsource.SimpliXStreamEventSource;
import dev.simplecore.simplix.stream.eventsource.SimpliXStreamEventSourceRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Two instances joined by a relay in memory that stands in for Redis Pub/Sub: whatever one
 * instance publishes is handed to the message handler of both, as a channel subscription does.
 * The event is raised on the instance that has no subscriber and has to reach the session
 * connected to the other one.
 */
@DisplayName("Event delivery across instances")
class CrossInstanceEventDeliveryTest {

    private static final String RESOURCE = "staff-call";
    private static final String EVENT_TYPE = "StaffCallChanged";

    /** One instance: its broadcaster, its event subscribers and its event handler. */
    private static final class Instance {
        final EventSubscriberRegistry subscribers = new EventSubscriberRegistry();
        final RedisBroadcaster broadcaster;
        final EventStreamHandler handler;
        final BroadcastMessageHandler inbound;

        Instance(String id, StringRedisTemplate template, ObjectMapper objectMapper) {
            broadcaster = RedisBroadcaster.resolvingLookupsOnReceipt(
                    template, objectMapper, new StreamProperties(), id, () -> List.of(subscribers), Runnable::run);
            handler = new EventStreamHandler(
                    new SimpliXStreamEventSourceRegistry(List.of(new PassThrough())), subscribers, broadcaster);
            inbound = new BroadcastMessageHandler(broadcaster);
        }
    }

    private static final class PassThrough implements SimpliXStreamEventSource {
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
    }

    private final List<Instance> instances = new ArrayList<>();
    private Instance a;
    private Instance b;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        doAnswer(invocation -> {
            String channel = invocation.getArgument(0);
            String json = invocation.getArgument(1);
            instances.forEach(instance -> instance.inbound.handleMessage(json, channel));
            return 1L;
        }).when(template).convertAndSend(anyString(), any(Object.class));
        a = new Instance("instance-a", template, objectMapper);
        b = new Instance("instance-b", template, objectMapper);
        instances.add(a);
        instances.add(b);
    }

    private static MessageSender activeSender() {
        MessageSender sender = mock(MessageSender.class);
        when(sender.isActive()).thenReturn(true);
        when(sender.send(any())).thenReturn(true);
        return sender;
    }

    private static Event event(Object payload) {
        Event event = mock(Event.class);
        when(event.getEventType()).thenReturn(EVENT_TYPE);
        when(event.getPayload()).thenReturn(payload);
        return event;
    }

    @Test
    @DisplayName("an event raised on an instance without subscribers reaches the session on the other instance")
    void eventReachesTheOtherInstance() {
        MessageSender board = activeSender();
        b.broadcaster.registerSender("session-b", board);
        b.subscribers.addSubscriber(SubscriptionKey.of(RESOURCE, Map.of("timezone", "Asia/Seoul")), "session-b");

        a.handler.onEvent(event(Map.of("callId", "c-1")));

        ArgumentCaptor<StreamMessage> sent = ArgumentCaptor.forClass(StreamMessage.class);
        verify(board).send(sent.capture());
        // The payload arrives as the JSON the raising instance serialized
        assertThat(sent.getValue().getPayload()).hasToString("{\"callId\":\"c-1\"}");
    }

    @Test
    @DisplayName("a session on the raising instance receives the event once")
    void localSessionReceivesOnce() {
        MessageSender desk = activeSender();
        a.broadcaster.registerSender("session-a", desk);
        a.subscribers.addSubscriber(SubscriptionKey.of(RESOURCE, Map.of()), "session-a");

        a.handler.onEvent(event(Map.of("callId", "c-2")));

        verify(desk).send(any(StreamMessage.class));
    }

    @Test
    @DisplayName("a session that did not subscribe to the resource receives nothing")
    void unsubscribedSessionReceivesNothing() {
        MessageSender other = activeSender();
        b.broadcaster.registerSender("session-b", other);
        b.subscribers.addSubscriber(SubscriptionKey.of("visit-board", Map.of()), "session-b");

        a.handler.onEvent(event(Map.of("callId", "c-3")));

        verify(other, never()).send(any());
    }
}
