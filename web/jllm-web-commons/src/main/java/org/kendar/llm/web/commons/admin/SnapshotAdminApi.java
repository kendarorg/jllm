package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.snapshot.SnapshotLink;
import org.kendar.llm.snapshot.SnapshotSettings;
import org.kendar.llm.web.commons.ApiException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code /api/admin/sandbox/snapshots}: the workspace snapshot store (backend, its settings, retention, per-step
 * snapshots), whether it answers, and the snapshots of a chat's steps. Secrets are {@code env:NAME} references; the
 * encryption key is never shown or stored, only whether {@value SnapshotSettings#KEY_ENV} is set.
 */
public final class SnapshotAdminApi {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {
    };

    private final SnapshotStoreSettings store;
    private final AgentHarness harness;

    public SnapshotAdminApi(SnapshotStoreSettings store, AgentHarness harness) {
        this.store = store;
        this.harness = harness;
    }

    /** {@code GET}: the settings in force, the backend, whether it answers, and whether the key comes from the environment. */
    public Map<String, Object> get() {
        SnapshotStoreSettings.Status st = store.status();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("settings", MAPPER.convertValue(st.settings().toJson(), OBJECT));
        out.put("backend", st.backend());
        out.put("ok", st.ok());
        if (st.error() != null) out.put("error", st.error());
        out.put("keyFromEnv", st.keyFromEnv());
        out.put("keyEnv", SnapshotSettings.KEY_ENV);
        out.put("editable", store.editable());
        return out;
    }

    /**
     * {@code PUT {settings, copyLatest}}: checks the new store (opened and pinged) and puts it in force on every node.
     * {@code copyLatest} (default true) copies the newest snapshot of each owner into it first.
     */
    public Map<String, Object> put(Map<String, Object> body) {
        if (!store.editable()) throw new ApiException(409, "The snapshot store is read-only here");
        Object settings = body == null ? null : body.get("settings");
        if (!(settings instanceof Map<?, ?>)) throw new ApiException(400, "'settings' must be an object");
        boolean copy = !(body.get("copyLatest") instanceof Boolean b) || b;
        JsonNode json = MAPPER.valueToTree(settings);
        int copied;
        try {
            copied = store.put(json, copy);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        AdminAudit.emit(harness, AdminAudit.actor(), "snapshots.update", "snapshots",
                store.current().toJson() + (copied > 0 ? "; copied the newest snapshot of " + copied + " owner(s)" : ""));
        Map<String, Object> out = get();
        out.put("copied", copied);
        return out;
    }

    /** {@code GET /chats/{chatId}}: the snapshots of the chat's steps, the newest first. */
    public List<Map<String, Object>> ofChat(String chatId) {
        return store.snapshots().links().ofChat(chatId).stream().map(SnapshotAdminApi::row).toList();
    }

    private static Map<String, Object> row(SnapshotLink l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("step", l.step());
        m.put("reason", l.reason());
        m.put("owner", l.owner());
        m.put("snapshot", l.snapshotId());
        m.put("backend", l.backend());
        m.put("createdAt", l.createdAt());
        m.put("size", l.size());
        m.put("added", l.added());
        m.put("durationMs", l.durationMs());
        return m;
    }
}
