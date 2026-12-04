package org.kendar.llm.harness.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * What must go when a user goes: one place that knows the clean-up steps. A part that holds data of a user registers
 * a named step ({@link #register}); the admin delete API and the sweep that removes expired temporary users call
 * {@link #drop}, which runs every step. The same parts register an exporter ({@link #registerExport}) so an
 * administrator can take the user's data out as a zip before the delete ({@link #export}).
 *
 * <p>Steps run by {@link Phase}: first the sessions are revoked and the runs cancelled ({@link Phase#REVOKE}), then the
 * data goes ({@link Phase#DATA}), the user row last ({@link Phase#ACCOUNT}). A step that fails does not stop the others
 * of its phase, but later phases are skipped (a user whose data is not all gone keeps the row, and so the login that
 * lets an administrator retry). Calling {@link #drop} again retries every step, so steps must be idempotent.
 */
public final class UserLifecycle {

    /** When a step runs: the phases run in this order. */
    public enum Phase {
        /** Sessions signed out, runs cancelled: nothing new can be written while the data goes. */
        REVOKE,
        /** The data of the user in every store. */
        DATA,
        /** The user row itself. */
        ACCOUNT
    }

    private record Step(Phase phase, Consumer<String> action) {
    }

    /** A section of the data export: writes what the part holds of the user into the sink. */
    @FunctionalInterface
    public interface Exporter {
        void export(String userId, Sink sink) throws IOException;
    }

    /** Where an exporter puts its files; paths are relative to the section. */
    public interface Sink {
        /** A JSON document. */
        void json(String path, Object value) throws IOException;

        /** Raw bytes. */
        void bytes(String path, byte[] data) throws IOException;

        /** A copy of a file. */
        void file(String path, Path file) throws IOException;
    }

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final Map<String, Step> steps = new LinkedHashMap<>();
    private final Map<String, Exporter> exporters = new LinkedHashMap<>();

    /**
     * Outcome of one drop.
     *
     * @param done    the steps that ran
     * @param failed  the steps that failed with their error
     * @param skipped the steps not run because an earlier phase failed
     */
    public record Result(List<String> done, Map<String, String> failed, List<String> skipped) {
        public boolean complete() {
            return failed.isEmpty() && skipped.isEmpty();
        }

        /** One line for the audit trail: every step with its outcome. */
        public String summary() {
            List<String> parts = new ArrayList<>();
            done.forEach(n -> parts.add(n + " ok"));
            failed.forEach((n, e) -> parts.add(n + " FAILED (" + e + ")"));
            skipped.forEach(n -> parts.add(n + " skipped"));
            return String.join(", ", parts);
        }
    }

    /** Outcome of an export: the sections written and those that failed with their error. */
    public record ExportResult(List<String> done, Map<String, String> failed) {
        public boolean complete() {
            return failed.isEmpty();
        }
    }

    /** As {@link #register(String, Phase, Consumer)} in {@link Phase#DATA}. */
    public UserLifecycle register(String name, Consumer<String> step) {
        return register(name, Phase.DATA, step);
    }

    /**
     * Adds a step; a name already registered is replaced.
     *
     * @param name  a short name, shown in the result and the logs ({@code sandbox}, {@code litellm-key}, ...)
     * @param phase when it runs
     * @param step  removes what the part holds of the user whose id it gets
     */
    public synchronized UserLifecycle register(String name, Phase phase, Consumer<String> step) {
        if (name == null || name.isBlank() || phase == null || step == null) {
            throw new IllegalArgumentException("a step needs a name, a phase and an action");
        }
        steps.put(name, new Step(phase, step));
        return this;
    }

    /** The names of the registered steps, in the order they run. */
    public synchronized List<String> steps() {
        List<String> out = new ArrayList<>();
        for (Phase p : Phase.values()) steps.forEach((n, s) -> {
            if (s.phase == p) out.add(n);
        });
        return List.copyOf(out);
    }

    /**
     * Runs every step for the user, phase by phase.
     *
     * @param userId the user that is deleted or expired
     */
    public Result drop(String userId) {
        return run(userId, Phase.values());
    }

    /**
     * Runs only the {@link Phase#REVOKE} steps (sessions signed out, runs cancelled, sandbox containers stopped): the
     * one-shot "disable user", which keeps every piece of data. Idempotent like {@link #drop}.
     */
    public Result revoke(String userId) {
        return run(userId, Phase.REVOKE);
    }

    private Result run(String userId, Phase... phases) {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("no user to drop");
        Map<String, Step> snapshot;
        synchronized (this) {
            snapshot = new LinkedHashMap<>(steps);
        }
        List<String> done = new ArrayList<>();
        Map<String, String> failed = new LinkedHashMap<>();
        List<String> skipped = new ArrayList<>();
        for (Phase phase : phases) {
            boolean earlierFailed = !failed.isEmpty();
            for (var e : snapshot.entrySet()) {
                if (e.getValue().phase != phase) continue;
                if (earlierFailed) {
                    skipped.add(e.getKey());
                    continue;
                }
                try {
                    e.getValue().action.accept(userId);
                    done.add(e.getKey());
                } catch (RuntimeException ex) { // boundary: one failing part must not leave the others undone
                    failed.put(e.getKey(), String.valueOf(ex.getMessage() == null ? ex : ex.getMessage()));
                }
            }
        }
        return new Result(List.copyOf(done), Collections.unmodifiableMap(failed), List.copyOf(skipped));
    }

    // ---- export

    /** Adds an export section; a name already registered is replaced. */
    public synchronized UserLifecycle registerExport(String section, Exporter exporter) {
        if (section == null || !section.matches("[a-z0-9-]{1,40}") || exporter == null) {
            throw new IllegalArgumentException("an export section needs a name of a-z, 0-9 and '-', and an exporter");
        }
        exporters.put(section, exporter);
        return this;
    }

    /** The names of the export sections, in order. */
    public synchronized List<String> sections() {
        return List.copyOf(exporters.keySet());
    }

    /**
     * Writes a zip with one folder per section and a {@code manifest.json} listing the sections and their outcome. A
     * failing section does not stop the others.
     */
    public ExportResult export(String userId, OutputStream out) throws IOException {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("no user to export");
        Map<String, Exporter> snapshot;
        synchronized (this) {
            snapshot = new LinkedHashMap<>(exporters);
        }
        List<String> done = new ArrayList<>();
        Map<String, String> failed = new LinkedHashMap<>();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            Set<String> names = new HashSet<>();
            for (var e : snapshot.entrySet()) {
                String prefix = e.getKey() + "/";
                Sink sink = new Sink() {
                    private void entry(String path, java.util.function.Consumer<OutputStream> body) throws IOException {
                        String name = prefix + path.replace('\\', '/').replaceAll("^/+", "");
                        if (name.contains("../") || !names.add(name)) return;
                        zip.putNextEntry(new ZipEntry(name));
                        body.accept(zip);
                        zip.closeEntry();
                    }

                    @Override
                    public void json(String path, Object value) throws IOException {
                        bytes(path, MAPPER.writeValueAsBytes(value));
                    }

                    @Override
                    public void bytes(String path, byte[] data) throws IOException {
                        entry(path, o -> {
                            try {
                                o.write(data);
                            } catch (IOException ex) {
                                throw new java.io.UncheckedIOException(ex);
                            }
                        });
                    }

                    @Override
                    public void file(String path, Path file) throws IOException {
                        try (InputStream in = Files.newInputStream(file)) {
                            entry(path, o -> {
                                try {
                                    in.transferTo(o);
                                } catch (IOException ex) {
                                    throw new java.io.UncheckedIOException(ex);
                                }
                            });
                        }
                    }
                };
                try {
                    e.getValue().export(userId, sink);
                    done.add(e.getKey());
                } catch (IOException | RuntimeException ex) { // boundary: one failing section must not lose the others
                    failed.put(e.getKey(), String.valueOf(ex.getMessage() == null ? ex : ex.getMessage()));
                }
            }
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("user", userId);
            manifest.put("exportedAt", java.time.Instant.now().toString());
            manifest.put("sections", done);
            manifest.put("failed", failed);
            manifest.put("notIncluded", List.of("audit records", "settings backups"));
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(MAPPER.writeValueAsBytes(manifest));
            zip.closeEntry();
        }
        return new ExportResult(List.copyOf(done), Collections.unmodifiableMap(failed));
    }
}
