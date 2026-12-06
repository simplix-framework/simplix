package dev.simplecore.simplix.stream.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import dev.simplecore.simplix.core.jackson.SimpliXEnumSerializer;
import dev.simplecore.simplix.stream.config.StreamProperties;
import dev.simplecore.simplix.stream.core.broadcast.MessageSender;
import dev.simplecore.simplix.stream.core.model.StreamMessage;
import dev.simplecore.simplix.stream.core.model.SubscriptionKey;
import dev.simplecore.simplix.stream.infrastructure.distributed.InstanceMessageCodec;
import dev.simplecore.simplix.stream.infrastructure.distributed.RedisBroadcaster;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A message of another instance, from the channel it arrived on to the session's sender. The
 * object mapper serializes an enum as the SimpliX starter does, as an object: the message has
 * to cross instances in a form that does not need that read back.
 */
@DisplayName("BroadcastMessageHandler")
class BroadcastMessageHandlerTest {

    private static final String PREFIX = "stream:data:";

    enum Urgency { NORMAL, URGENT }

    private ObjectMapper objectMapper;
    private InstanceMessageCodec codec;
    private RedisBroadcaster receiver;
    private SimpliXStreamDistributedConfiguration.BroadcastMessageHandler handler;
    private MessageSender sender;

    @BeforeEach
    @SuppressWarnings({"rawtypes", "unchecked"})
    void setUp() {
        SimpleModule enums = new SimpleModule();
        enums.addSerializer((Class) Enum.class, new SimpliXEnumSerializer());
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(enums);
        codec = new InstanceMessageCodec(objectMapper);
        receiver = new RedisBroadcaster(mock(StringRedisTemplate.class), objectMapper, new StreamProperties(),
                "receiver", List.of(key -> Set.of("session-1")));
        handler = new SimpliXStreamDistributedConfiguration.BroadcastMessageHandler(receiver);
        sender = mock(MessageSender.class);
        when(sender.isActive()).thenReturn(true);
        receiver.registerSender("session-1", sender);
    }

    @Test
    @DisplayName("a broadcast of another instance is sent to the session with the JSON that instance serialized")
    void broadcastIsDelivered() throws Exception {
        SubscriptionKey key = SubscriptionKey.of("stock", Map.of());
        StreamMessage message = StreamMessage.data(key, Map.of("urgency", Urgency.URGENT));
        String json = codec.encodeBroadcast("source", key.toKeyString(), Set.of(), message);

        handler.handleMessage(json, PREFIX + key.toKeyString());

        ArgumentCaptor<StreamMessage> sent = ArgumentCaptor.forClass(StreamMessage.class);
        verify(sender).send(sent.capture());
        assertThat(sent.getValue().getType()).isEqualTo(StreamMessage.MessageType.DATA);
        assertThat(sent.getValue().getResource()).isEqualTo("stock");
        assertThat(sent.getValue().serialize(objectMapper)).isEqualTo(message.serialize(objectMapper));
    }

    @Test
    @DisplayName("a message for one session is told from a broadcast by its channel")
    void directIsDelivered() throws Exception {
        StreamMessage message = StreamMessage.data(SubscriptionKey.of("stock", Map.of()), Map.of("price", 150));
        String json = codec.encodeDirect("source", "session-1", message);

        handler.handleMessage(json, PREFIX + "direct:session-1");

        verify(sender).send(any(StreamMessage.class));
    }

    @Test
    @DisplayName("a message this instance published itself is not sent again")
    void ownMessageIsIgnored() throws Exception {
        SubscriptionKey key = SubscriptionKey.of("stock", Map.of());
        String json = codec.encodeBroadcast("receiver", key.toKeyString(), Set.of(),
                StreamMessage.data(key, Map.of("price", 150)));

        handler.handleMessage(json, PREFIX + key.toKeyString());

        verify(sender, never()).send(any());
    }

    @Test
    @DisplayName("a message that cannot be read is dropped without an exception")
    void unreadableMessageIsDropped() {
        assertThatCode(() -> handler.handleMessage("not valid json", PREFIX + "stock"))
                .doesNotThrowAnyException();
        verify(sender, never()).send(any());
    }
}
