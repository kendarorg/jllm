package org.kendar.llm.web.commons;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.SettingsSink;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The users an administrator disabled: they cannot sign in and an existing session no longer counts, so every request
 * answers 401, but their data stays (unlike a delete). Kept in memory and mirrored to the settings store (section
 * {@value #SECTION}, a host section); every reload of the store updates it, so with a shared cluster the change reaches
 * the other nodes at once ({@code ClusterSettings}); {@link #refresh} and the poll are the fallback.
 * The flag goes with the user ({@code UserLifecycle}), so a user created later under the same id starts enabled.
 */
public final class DisabledUsers {

    /** The stored section: an object {@code {userId: {since, by, reason}}}. */
    public static final String SECTION = "web.disabledUsers";

    /** Why and when a user was disabled. */
    public record Entry(Instant since, String by, String reason) {
    }

    private final SettingsSink sink;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    /** @param sink where the state is mirrored; null = memory only */
    public DisabledUsers(SettingsSink sink) {
        this.sink = sink;
        readStored();
        // another node's change, reloaded on a cluster signal or by the poll: read without this object's lock
        if (sink != null) sink.onChange(sections -> reread());
    }

    /** Replaces the entries with the stored ones, without the lock of this object. */
    private void reread() {
        Map<String, Entry> stored = new java.util.HashMap<>();
        readInto(stored);
        entries.keySet().retainAll(stored.keySet());
        entries.putAll(stored);
    }

    /** Nobody disabled, memory only. */
    public static DisabledUsers none() {
        return new DisabledUsers(null);
    }

    public boolean isDisabled(String userId) {
        return userId != null && entries.containsKey(userId);
    }

    public Optional<Entry> get(String userId) {
        return Optional.ofNullable(userId == null ? null : entries.get(userId));
    }

    /** Marks the user disabled (again: the first time and reason are kept). */
    public synchronized void disable(String userId, String by, String reason) {
        entries.putIfAbsent(userId, new Entry(Instant.now(), by, reason == null || reason.isBlank() ? null : reason.strip()));
        store();
    }

    /** Enables the user; idempotent. */
    public synchronized void enable(String userId) {
        if (entries.remove(userId) != null) store();
    }

    /** Reads the stored state again (another node changed it). */
    public synchronized void refresh() {
        if (sink == null) return;
        sink.reload();
        entries.clear();
        readStored();
    }

    /** Polls the store every {@code seconds} on a daemon thread (shared SQL store, several nodes). */
    public void poll(int seconds) {
        if (sink == null || seconds <= 0) return;
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(seconds * 1000L);
                    refresh();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) { // boundary: a failed read keeps the state in memory
                    org.slf4j.LoggerFactory.getLogger(DisabledUsers.class).warn("Disabled users not read: {}", e.toString());
                }
            }
        }, "jllm-disabled-users-poll");
        t.setDaemon(true);
        t.start();
    }

    private void store() {
        if (sink == null) return;
        if (entries.isEmpty()) {
            sink.remove(SECTION);
            return;
        }
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        entries.forEach((id, e) -> {
            ObjectNode o = n.putObject(id);
            if (e.since() != null) o.put("since", e.since().toString());
            if (e.by() != null) o.put("by", e.by());
            if (e.reason() != null) o.put("reason", e.reason());
        });
        sink.put(SECTION, n);
    }

    private void readStored() {
        readInto(entries);
    }

    private void readInto(Map<String, Entry> into) {
        if (sink == null) return;
        Optional<JsonNode> n = sink.get(SECTION);
        if (n.isEmpty() || !n.get().isObject()) return;
        n.get().fields().forEachRemaining(f -> {
            JsonNode v = f.getValue();
            Instant since = null;
            try {
                since = v.hasNonNull("since") ? Instant.parse(v.get("since").asText()) : null;
            } catch (java.time.format.DateTimeParseException e) {
                // an unreadable time keeps the user disabled
            }
            into.put(f.getKey(), new Entry(since, v.hasNonNull("by") ? v.get("by").asText() : null,
                    v.hasNonNull("reason") ? v.get("reason").asText() : null));
        });
    }
}
