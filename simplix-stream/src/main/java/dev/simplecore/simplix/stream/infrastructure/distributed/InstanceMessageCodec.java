package dev.simplecore.simplix.stream.infrastructure.distributed;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.simplecore.simplix.stream.core.model.StreamMessage;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The form a message takes between instances.
 * <p>
 * The sending instance serializes the message for clients once, with the application's
 * object mapper, and sends that JSON along. The receiving instance writes the same JSON to
 * its sessions, so a client reads one form whichever instance raised the event. The fields an
 * instance needs to route and send the message travel beside it as plain values, written and
 * read by a mapper of this class's own: what the application's mapper does to an enum or a
 * date never has to be read back.
 */
public final class InstanceMessageCodec {

    private static final ObjectMapper PLAIN = new ObjectMapper();

    private final ObjectMapper clientMapper;

    /**
     * @param clientMapper the application's object mapper, the one sessions serialize with
     */
    public InstanceMessageCodec(ObjectMapper clientMapper) {
        this.clientMapper = clientMapper;
    }

    /** A broadcast as it arrived from another instance. */
    public record Broadcast(String sourceInstance, String subscriptionKey, Set<String> sessionIds, StreamMessage message) {
    }

    /** A message for one session as it arrived from another instance. */
    public record Direct(String sourceInstance, String sessionId, StreamMessage message) {
    }

    public String encodeBroadcast(String sourceInstance, String subscriptionKey, Set<String> sessionIds,
                           StreamMessage message) throws JsonProcessingException {
        ObjectNode node = encodeMessage(sourceInstance, message);
        node.put("subscriptionKey", subscriptionKey);
        ArrayNode ids = node.putArray("sessionIds");
        sessionIds.forEach(ids::add);
        return PLAIN.writeValueAsString(node);
    }

    public String encodeDirect(String sourceInstance, String sessionId, StreamMessage message)
            throws JsonProcessingException {
        ObjectNode node = encodeMessage(sourceInstance, message);
        node.put("sessionId", sessionId);
        return PLAIN.writeValueAsString(node);
    }

    public Broadcast decodeBroadcast(String json) throws JsonProcessingException {
        JsonNode node = PLAIN.readTree(json);
        Set<String> sessionIds = new LinkedHashSet<>();
        node.path("sessionIds").forEach(id -> sessionIds.add(id.asText()));
        return new Broadcast(node.path("sourceInstance").asText(), text(node, "subscriptionKey"),
                sessionIds, decodeMessage(node));
    }

    public Direct decodeDirect(String json) throws JsonProcessingException {
        JsonNode node = PLAIN.readTree(json);
        return new Direct(node.path("sourceInstance").asText(), text(node, "sessionId"), decodeMessage(node));
    }

    private ObjectNode encodeMessage(String sourceInstance, StreamMessage message) throws JsonProcessingException {
        ObjectNode node = PLAIN.createObjectNode();
        node.put("sourceInstance", sourceInstance);
        node.put("type", message.getType().name());
        node.put("messageKey", message.getSubscriptionKey());
        node.put("resource", message.getResource());
        if (message.getTimestamp() != null) {
            node.put("timestamp", message.getTimestamp().toEpochMilli());
        }
        node.put("errorCode", message.getErrorCode());
        node.put("message", message.getMessage());
        if (message.getPayload() != null) {
            node.put("payload", clientMapper.writeValueAsString(message.getPayload()));
        }
        node.put("clientJson", message.serialize(clientMapper));
        return node;
    }

    private StreamMessage decodeMessage(JsonNode node) throws JsonProcessingException {
        String payload = text(node, "payload");
        StreamMessage message = StreamMessage.builder()
                .type(StreamMessage.MessageType.valueOf(node.path("type").asText()))
                .subscriptionKey(text(node, "messageKey"))
                .resource(text(node, "resource"))
                .payload(payload == null ? null : PLAIN.readTree(payload))
                .timestamp(node.hasNonNull("timestamp") ? Instant.ofEpochMilli(node.get("timestamp").asLong()) : null)
                .errorCode(text(node, "errorCode"))
                .message(text(node, "message"))
                .build();
        return message.serializedAs(text(node, "clientJson"));
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }
}
