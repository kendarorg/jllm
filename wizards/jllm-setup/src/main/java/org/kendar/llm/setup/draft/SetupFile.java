package org.kendar.llm.setup.draft;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * {@code setup.json}: the last values of everything the wizard decides that jllm's own settings do not hold: the wizard
 * choices (interface, store target, level, auth mode, plugin folder, jars), the run options of group 8 and the draft
 * folder. It sits next to the setup jar, so a release folder keeps its own; a path inside that folder is written
 * relative to it (the folder can be moved), any other path as given.
 */
public final class SetupFile {

    public static final String NAME = "setup.json";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /**
     * @param draftDir the draft folder of the last run
     * @param choices  the wizard choices; null before group 0 is saved
     * @param run      the run options of group 8; null = defaults
     * @param publicUrl the public URL of jllm-web given in group 2; null = not given
     */
    public record Content(String draftDir, WizardChoices choices, Run run, String publicUrl) {
        static final Content EMPTY = new Content(null, null, null, null);
    }

    /**
     * @param port         web server port; null keeps the jllm default
     * @param smallModel   CLI: {@code --small-model}
     * @param trustProject CLI: {@code --trust-project}
     */
    public record Run(Integer port, boolean smallModel, boolean trustProject) {
        public static final Run DEFAULT = new Run(null, false, false);
    }

    private final Path file;

    public SetupFile(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    /**
     * {@code setup.json} next to the jar the setup runs from when that folder is writable; else (classes folder, or a
     * read-only installation) in {@code fallbackDir}.
     */
    public static SetupFile beside(Path jar, Path fallbackDir) {
        if (jar != null && Files.isRegularFile(jar) && jar.getFileName().toString().endsWith(".jar")) {
            Path dir = jar.toAbsolutePath().normalize().getParent();
            if (dir != null && Files.isWritable(dir)) {
                return new SetupFile(dir.resolve(NAME));
            }
        }
        return new SetupFile(fallbackDir.resolve(NAME));
    }

    public Path file() {
        return file;
    }

    public synchronized Optional<String> draftDir() {
        return Optional.ofNullable(read().draftDir());
    }

    public synchronized Optional<WizardChoices> choices() {
        return Optional.ofNullable(read().choices());
    }

    public synchronized Run run() {
        Run run = read().run();
        return run == null ? Run.DEFAULT : run;
    }

    public synchronized void writeDraftDir(Path draftDir) {
        update(c -> new Content(draftDir.toString(), c.choices(), c.run(), c.publicUrl()));
    }

    public synchronized void writeChoices(WizardChoices choices) {
        update(c -> new Content(c.draftDir(), choices, c.run(), c.publicUrl()));
    }

    public synchronized void writeRun(Run run) {
        update(c -> new Content(c.draftDir(), c.choices(), run, c.publicUrl()));
    }

    public synchronized Optional<String> publicUrl() {
        return Optional.ofNullable(read().publicUrl());
    }

    /** @param publicUrl null clears it */
    public synchronized void writePublicUrl(String publicUrl) {
        update(c -> new Content(c.draftDir(), c.choices(), c.run(), publicUrl));
    }

    private void update(UnaryOperator<Content> change) {
        write(change.apply(read()));
    }

    private Content read() {
        if (!Files.isRegularFile(file)) {
            return Content.EMPTY;
        }
        try {
            return resolved(MAPPER.readValue(file.toFile(), Content.class));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    private void write(Content content) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), NAME, ".tmp");
            try {
                MAPPER.writeValue(tmp.toFile(), relative(content));
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + file, e);
        }
    }

    private Content relative(Content c) {
        return mapPaths(c, this::toFile);
    }

    private Content resolved(Content c) {
        return mapPaths(c, this::fromFile);
    }

    private static Content mapPaths(Content c, UnaryOperator<String> map) {
        WizardChoices w = c.choices();
        if (w != null) {
            WizardChoices.Store store = w.store() == null ? null
                    : new WizardChoices.Store(w.store().kind(), map.apply(w.store().directory()), w.store().jdbcUrl());
            w = new WizardChoices(w.ui(), store, w.level(), w.authMode(), w.oidc(), map.apply(w.pluginDir()),
                    map.apply(w.webJar()), map.apply(w.cliJar()));
        }
        return new Content(map.apply(c.draftDir()), w, c.run(), c.publicUrl());
    }

    /** A path inside the folder of setup.json becomes relative to it, with forward slashes; any other stays as given. */
    String toFile(String path) {
        if (path == null || path.isBlank()) {
            return path;
        }
        Path p = Path.of(path);
        if (!p.isAbsolute()) {
            return path;
        }
        Path dir = file.getParent();
        Path normal = p.normalize();
        if (!normal.startsWith(dir) || normal.equals(dir)) {
            return path;
        }
        return dir.relativize(normal).toString().replace('\\', '/');
    }

    /** A relative path is relative to the folder of setup.json; a path with a root (absolute, or {@code /x} on Windows) stays. */
    String fromFile(String path) {
        if (path == null || path.isBlank()) {
            return path;
        }
        Path p = Path.of(path);
        if (p.isAbsolute() || p.getRoot() != null) {
            return path;
        }
        return file.getParent().resolve(p).normalize().toString();
    }
}
