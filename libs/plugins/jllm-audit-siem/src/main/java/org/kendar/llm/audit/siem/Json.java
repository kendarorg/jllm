package org.kendar.llm.audit.siem;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.audit.AuditRecord;

/** JSON form of a record shared by the sinks. */
final class Json {
    static final ObjectMapper MAPPER = new ObjectMapper();

    private Json() {
    }

    static ObjectNode node(AuditRecord r) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("id", r.id());
        n.put("at", r.at().toString());
        put(n, "actor", r.actor());
        n.put("action", r.action());
        put(n, "target", r.target());
        put(n, "detail", r.detail());
        put(n, "node", r.node());
        put(n, "chatId", r.chatId());
        return n;
    }

    static String text(Object o) {
        try {
            return MAPPER.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void put(ObjectNode n, String k, String v) {
        if (v != null) n.put(k, v);
    }
}
