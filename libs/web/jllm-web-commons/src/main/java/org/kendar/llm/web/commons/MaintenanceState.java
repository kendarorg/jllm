package org.kendar.llm.web.commons;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.SettingsSink;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * The maintenance mode: {@link Mode#OFF}, {@link Mode#ENTERING} (running turns are drained) or {@link Mode#ON}. While
 * it is not {@code OFF} the {@link Gate} refuses every request of a non-administrator with 503 and
 * {@code /api/health/ready} says not ready (the backup module adds the check). Kept in memory and mirrored to the
 * settings store (section {@value #SECTION}, a host section), so a restart in the middle of a restore comes back in
 * maintenance: a state read as {@code ENTERING} at start is {@code ON}. With a shared SQL store the other nodes pick
 * the change up with {@link #refresh} (see {@link #poll}); the file store is single node. Never leaves by itself.
 */
public final class MaintenanceState {

    /** The anonymous status of the mode (the sign-in page shows its message). */
    public static final String PUBLIC_PATH = "/api/maintenance";
    /** The stored section. */
    public static final String SECTION = "web.maintenance";
    /** Seconds a refused client is told to wait. */
    public static final int RETRY_AFTER_SECONDS = 30;

    /** The states. */
    public enum Mode {OFF, ENTERING, ON}

    /** What is shown to users and administrators. */
    public record View(Mode mode, String message, Instant since) {
    }

    private final SettingsSink sink;
    private volatile View view = new View(Mode.OFF, null, null);

    /** @param sink where the state is mirrored; null = memory only */
    public MaintenanceState(SettingsSink sink) {
        this.sink = sink;
        readStored(true);
        // another node's change, reloaded on a cluster signal or by the poll: read without this object's lock
        if (sink != null) sink.onChange(sections -> readStored(false));
    }

    /** A state kept in memory only, off. */
    public static MaintenanceState none() {
        return new MaintenanceState(null);
    }

    public Mode mode() {
        return view.mode();
    }

    public View view() {
        return view;
    }

    /** Whether requests of non-administrators are refused (entering or on). */
    public boolean active() {
        return view.mode() != Mode.OFF;
    }

    /** Starts entering: new work is refused while running turns finish. No effect when already active. */
    public synchronized void enter(String message) {
        if (view.mode() != Mode.OFF) return;
        set(new View(Mode.ENTERING, message, Instant.now()));
    }

    /** Draining is over: fully on. */
    public synchronized void on() {
        View v = view;
        set(new View(Mode.ON, v.message(), v.since() == null ? Instant.now() : v.since()));
    }

    /** Back to normal. */
    public synchronized void leave() {
        set(new View(Mode.OFF, null, null));
    }

    /** Reads the stored state again (another node changed it). */
    public synchronized void refresh() {
        if (sink == null) return;
        sink.reload();
        readStored(false);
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
                    org.slf4j.LoggerFactory.getLogger(MaintenanceState.class).warn("Maintenance state not read: {}", e.toString());
                }
            }
        }, "jllm-maintenance-poll");
        t.setDaemon(true);
        t.start();
    }

    private void set(View next) {
        if (sink != null) {
            if (next.mode() == Mode.OFF) {
                sink.remove(SECTION);
            } else {
                ObjectNode n = JsonNodeFactory.instance.objectNode();
                n.put("mode", next.mode().name());
                if (next.message() != null) n.put("message", next.message());
                if (next.since() != null) n.put("since", next.since().toString());
                sink.put(SECTION, n);
            }
        }
        view = next;
    }

    private void readStored(boolean boot) {
        if (sink == null) return;
        Optional<JsonNode> n = sink.get(SECTION);
        if (n.isEmpty()) {
            view = new View(Mode.OFF, null, null);
            return;
        }
        Mode m;
        try {
            m = Mode.valueOf(n.get().path("mode").asText("ON"));
        } catch (IllegalArgumentException e) {
            m = Mode.ON; // unreadable: stay closed
        }
        if (m == Mode.OFF) {
            view = new View(Mode.OFF, null, null);
            return;
        }
        if (boot && m == Mode.ENTERING) m = Mode.ON; // a restart in the middle of entering: nothing drains any more
        Instant since = n.get().hasNonNull("since") ? Instant.parse(n.get().get("since").asText()) : null;
        view = new View(m, n.get().hasNonNull("message") ? n.get().get("message").asText() : null, since);
    }

    /** The public view as JSON: {@code {mode, message, since}}. */
    public Map<String, Object> json() {
        View v = view;
        java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("mode", v.mode().name());
        if (v.message() != null) m.put("message", v.message());
        if (v.since() != null) m.put("since", v.since().toString());
        return m;
    }
}
