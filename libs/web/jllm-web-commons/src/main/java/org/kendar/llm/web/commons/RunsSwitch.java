package org.kendar.llm.web.commons;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.SettingsSink;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The global kill switch "runs disabled": while it is on, a non-administrator cannot start a run (the chat API answers
 * 503 with the message of the administrator); everything else works, so users still read their chats, and
 * {@code /api/health/ready} is not affected (unlike {@link MaintenanceState}). Runs already in progress are not
 * cancelled. Kept in memory and mirrored to the settings store (section {@value #SECTION}, a host section), so a restart
 * keeps it; it stops chat turns, flow runs and task runs (published as a {@code RunStartGate}). Every reload of the
 * store updates it: with a shared cluster the change reaches the other nodes at once ({@code ClusterSettings}); the
 * poll ({@link #poll}) is the fallback.
 */
public final class RunsSwitch implements org.kendar.llm.harness.workflows.RunStartGate {

    /** The stored section. */
    public static final String SECTION = "web.runsDisabled";
    /** Seconds a refused client is told to wait. */
    public static final int RETRY_AFTER_SECONDS = 60;

    /** The state: {@code since} and {@code by} are null when runs are enabled. */
    public record View(boolean disabled, String message, Instant since, String by) {
    }

    private final SettingsSink sink;
    private volatile View view = new View(false, null, null, null);

    /** @param sink where the state is mirrored; null = memory only */
    public RunsSwitch(SettingsSink sink) {
        this.sink = sink;
        readStored();
        // another node's change, reloaded on a cluster signal or by the poll: read without this object's lock
        if (sink != null) sink.onChange(sections -> readStored());
    }

    /** A switch kept in memory only, runs enabled. */
    public static RunsSwitch none() {
        return new RunsSwitch(null);
    }

    public View view() {
        return view;
    }

    /** Whether non-administrators are refused a run start. */
    public boolean disabled() {
        return view.disabled();
    }

    /** {@inheritDoc} Flows and tasks ask this through the harness services; the chat API asks {@link #disabled}. */
    @Override
    public String refusal(boolean admin) {
        return view.disabled() && !admin ? refusal() : null;
    }

    /** The text of the refusal a user gets. */
    public String refusal() {
        String m = view.message();
        return "Runs are disabled by the administrator" + (m == null || m.isBlank() ? "" : ": " + m)
                + ". Your chats stay readable; try again later.";
    }

    /** Turns runs off (or changes the message while they are off). */
    public synchronized void disable(String message, String by) {
        View v = view;
        set(new View(true, message == null || message.isBlank() ? null : message.strip(),
                v.disabled() && v.since() != null ? v.since() : Instant.now(), by));
    }

    /** Turns runs back on. */
    public synchronized void enable() {
        set(new View(false, null, null, null));
    }

    /** Reads the stored state again (another node changed it). */
    public synchronized void refresh() {
        if (sink == null) return;
        sink.reload();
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
                    org.slf4j.LoggerFactory.getLogger(RunsSwitch.class).warn("Runs switch not read: {}", e.toString());
                }
            }
        }, "jllm-runs-switch-poll");
        t.setDaemon(true);
        t.start();
    }

    private void set(View next) {
        if (sink != null) {
            if (!next.disabled()) {
                sink.remove(SECTION);
            } else {
                ObjectNode n = JsonNodeFactory.instance.objectNode();
                n.put("disabled", true);
                if (next.message() != null) n.put("message", next.message());
                if (next.since() != null) n.put("since", next.since().toString());
                if (next.by() != null) n.put("by", next.by());
                sink.put(SECTION, n);
            }
        }
        view = next;
    }

    private void readStored() {
        if (sink == null) return;
        Optional<JsonNode> n = sink.get(SECTION);
        if (n.isEmpty() || !n.get().path("disabled").asBoolean(true)) {
            view = new View(false, null, null, null);
            return;
        }
        JsonNode v = n.get();
        Instant since;
        try {
            since = v.hasNonNull("since") ? Instant.parse(v.get("since").asText()) : null;
        } catch (java.time.format.DateTimeParseException e) {
            since = null;
        }
        view = new View(true, v.hasNonNull("message") ? v.get("message").asText() : null, since,
                v.hasNonNull("by") ? v.get("by").asText() : null); // unreadable but present: stay disabled
    }

    /** The state as JSON: {@code {disabled, message, since, by}}. */
    public Map<String, Object> json() {
        View v = view;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("disabled", v.disabled());
        if (v.message() != null) m.put("message", v.message());
        if (v.since() != null) m.put("since", v.since().toString());
        if (v.by() != null) m.put("by", v.by());
        return m;
    }
}
