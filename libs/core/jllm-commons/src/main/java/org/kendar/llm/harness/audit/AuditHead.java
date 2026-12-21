package org.kendar.llm.harness.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Objects;

/**
 * The newest record of a chain, or the record an anchor names.
 *
 * @param id     the record id
 * @param seq    its position in the chain: the SQL {@code seq}; for the file store the line number across the files
 *               kept, which retention shifts
 * @param hash   its hash ({@link AuditChain})
 * @param action its action ({@link #ANCHOR} for an anchor record); null when read from an anchor
 */
public record AuditHead(String id, long seq, String hash, String action) {

    /**
     * The action of an anchor record: actor {@code system}, target the id of the record it names, detail
     * {@link #anchorDetail()}. It copies the chain head into the trail, so every system the trail is forwarded to holds
     * it; {@link AuditStore#verify()} checks it against the record it names.
     */
    public static final String ANCHOR = "audit.anchor";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public AuditHead {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(hash, "hash");
    }

    /** True when this record is itself an anchor. */
    public boolean anchor() {
        return ANCHOR.equals(action);
    }

    /** The detail of the anchor record naming this head: {@code {"seq":..,"hash":".."}}. */
    public String anchorDetail() {
        return MAPPER.createObjectNode().put("seq", seq).put("hash", hash).toString();
    }

    /** The head an anchor record names; null when the record is not a readable anchor. */
    public static AuditHead ofAnchor(AuditRecord r) {
        if (r == null || !ANCHOR.equals(r.action()) || r.target() == null || r.detail() == null) return null;
        try {
            JsonNode n = MAPPER.readTree(r.detail());
            if (n == null || !n.path("seq").canConvertToLong() || !n.path("hash").isTextual()) return null;
            return new AuditHead(r.target(), n.get("seq").asLong(), n.get("hash").asText(), null);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }
}
