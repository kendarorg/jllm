package org.kendar.llm.harness.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * The hash chain shared by every audit store. A record is written as one canonical JSON line (fixed field order:
 * {@code prev}, {@code id}, {@code at}, {@code actor}, {@code action}, {@code target}, {@code detail}, {@code node},
 * {@code chatId}), where {@code prev} is the SHA-256 (hex) of the line before it, {@code null} for the first. The hash
 * of a record is the SHA-256 of its line. Changing or removing a record changes the hash the next record names.
 */
public final class AuditChain {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AuditChain() {
    }

    /** A record and the hash of the record before it, as read back from a line. */
    public record Link(AuditRecord record, String prev) {
    }

    /** The canonical line of a record (no line break). */
    public static String line(AuditRecord r, String prev) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("prev", prev);
        n.put("id", r.id());
        n.put("at", r.at().toString());
        n.put("actor", r.actor());
        n.put("action", r.action());
        n.put("target", r.target());
        n.put("detail", r.detail());
        n.put("node", r.node());
        n.put("chatId", r.chatId());
        try {
            return MAPPER.writeValueAsString(n);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot write an audit record", e);
        }
    }

    /** SHA-256 of the line, lowercase hex. */
    public static String hash(String line) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(d.digest(line.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** The hash of the record as chained after {@code prev}. */
    public static String hash(AuditRecord r, String prev) {
        return hash(line(r, prev));
    }

    /**
     * Reads a line written by {@link #line}.
     *
     * @throws IllegalArgumentException when it is not such a line
     */
    public static Link parse(String line) {
        try {
            JsonNode n = MAPPER.readTree(line);
            if (n == null || !n.isObject() || !n.hasNonNull("id") || !n.hasNonNull("at") || !n.hasNonNull("action")) {
                throw new IllegalArgumentException("Not an audit line");
            }
            AuditRecord r = new AuditRecord(n.get("id").asText(), Instant.parse(n.get("at").asText()), text(n, "actor"),
                    n.get("action").asText(), text(n, "target"), text(n, "detail"), text(n, "node"), text(n, "chatId"));
            return new Link(r, text(n, "prev"));
        } catch (JsonProcessingException | java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("Not an audit line: " + e.getMessage(), e);
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }
}
