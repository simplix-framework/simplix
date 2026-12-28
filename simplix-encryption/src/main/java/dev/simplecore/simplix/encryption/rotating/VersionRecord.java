package dev.simplecore.simplix.encryption.rotating;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.regex.Pattern;

/**
 * Which key version of a purpose new data is written with.
 *
 * @param previous Version written until {@code switchAt}; null when there is none
 * @param current  Version written from {@code switchAt} on
 * @param switchAt Instant of the switch; null when there is none
 */
public record VersionRecord(String previous, String current, Instant switchAt) {

    static final Pattern VERSION = Pattern.compile("v[1-9][0-9]*");

    /**
     * Orders versions by their number, which may be longer than a {@code long}. Without leading zeros
     * the longer number is the higher one.
     */
    static final Comparator<String> BY_NUMBER =
            Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder());

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** @return the record of a purpose that has its first key only */
    public static VersionRecord first() {
        return new VersionRecord(null, "v1", null);
    }

    /**
     * @param now Time of the write
     * @return the version to write with
     */
    public String writeVersion(Instant now) {
        return previous != null && switchAt != null && now.isBefore(switchAt) ? previous : current;
    }

    public String toJson() {
        ObjectNode node = MAPPER.createObjectNode();
        if (previous != null) {
            node.put("previous", previous);
        }
        node.put("current", current);
        if (switchAt != null) {
            node.put("switch_at", switchAt.toString());
        }
        return node.toString();
    }

    /**
     * @param json Content of a version record
     * @return the record
     * @throws KeyStoreException when the content is not a version record
     */
    public static VersionRecord fromJson(String json) {
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new KeyStoreException("The version record is not valid JSON", e);
        }
        String current = version(node, "current");
        if (current == null) {
            throw new KeyStoreException("The version record names no current version");
        }
        String switchAt = text(node, "switch_at");
        try {
            return new VersionRecord(version(node, "previous"), current,
                    switchAt == null ? null : Instant.parse(switchAt));
        } catch (DateTimeParseException e) {
            throw new KeyStoreException("The switch_at of the version record is not an instant", e);
        }
    }

    private static String version(JsonNode node, String field) {
        String version = text(node, field);
        if (version != null && !VERSION.matcher(version).matches()) {
            throw new KeyStoreException("The " + field + " of the version record is not a version");
        }
        return version;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null) {
            return null;
        }
        if (!value.isTextual()) {
            throw new KeyStoreException("The " + field + " of the version record is not a string");
        }
        return value.textValue();
    }
}
