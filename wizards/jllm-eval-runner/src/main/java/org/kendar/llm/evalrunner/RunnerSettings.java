package org.kendar.llm.evalrunner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * What the runner remembers: the last values of each bench and the environment variables of the runs
 * ({@code DOCKER_HOST}, prices, ...), in {@code settings.json} of the runner folder. Secret variables (keys, tokens,
 * passwords) are held in memory only, for the life of the runner, and never written or sent back.
 */
public final class RunnerSettings {

    /** Known variables shown in the environment form; others can be added. */
    public static final Set<String> KNOWN_SECRETS = Set.of(
            "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GEMINI_API_KEY", "GROK_API_KEY", "QWEN_API_KEY",
            "NVIDIA_API_KEY", "OPENCODE_ENDPOINT_KEY", "TARGET_API_KEY", "JUDGE_API_KEY");
    public static final Set<String> KNOWN_PLAIN = Set.of(
            "DOCKER_HOST", "PRICE_INPUT", "PRICE_OUTPUT", "PRICE_CACHE_READ", "PRICE_CACHE_WRITE", "JLLM_CLI_JAR");

    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,99}");
    private static final Pattern SECRET = Pattern.compile("(?i).*(KEY|TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL).*");
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    record Stored(Map<String, Map<String, String>> values, Map<String, String> env,
                  Map<String, Map<String, String>> models, String activePreset) {
    }

    private final Path file;
    private final Map<String, Map<String, String>> values = new TreeMap<>();
    private final Map<String, String> plain = new TreeMap<>();
    private final Map<String, Map<String, String>> models = new TreeMap<>();
    private String activePreset = "";
    private final Map<String, String> secrets = new TreeMap<>();

    public RunnerSettings(Path file) {
        this.file = file;
        if (Files.isRegularFile(file)) {
            try {
                Stored stored = MAPPER.readValue(file.toFile(), Stored.class);
                if (stored.values() != null) {
                    stored.values().forEach((bench, v) -> values.put(bench, new LinkedHashMap<>(v)));
                }
                if (stored.activePreset() != null) {
                    activePreset = stored.activePreset();
                }
                if (stored.models() != null) {
                    stored.models().forEach((name, m) -> models.put(name, new LinkedHashMap<>(m)));
                }
                if (stored.env() != null) {
                    stored.env().forEach((name, value) -> {
                        if (NAME.matcher(name).matches() && !isSecret(name)) {
                            plain.put(name, value);
                        }
                    });
                }
            } catch (IOException e) {
                System.err.println("Ignoring unreadable " + file + ": " + e.getMessage());
            }
        }
    }

    public Path file() {
        return file;
    }

    public static boolean isSecret(String name) {
        return KNOWN_SECRETS.contains(name) || SECRET.matcher(name).matches();
    }

    public synchronized Map<String, String> values(String bench) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values.getOrDefault(bench, Map.of())));
    }

    public synchronized void saveValues(String bench, Map<String, String> benchValues) {
        values.put(bench, new LinkedHashMap<>(benchValues));
        write();
    }

    /** The plain variables, and the secret ones set in this session. */
    public synchronized Map<String, String> environment() {
        Map<String, String> out = new TreeMap<>(plain);
        out.putAll(secrets);
        return out;
    }

    public synchronized Map<String, String> plain() {
        return Collections.unmodifiableMap(new TreeMap<>(plain));
    }

    public synchronized Set<String> secretNames() {
        return Set.copyOf(secrets.keySet());
    }

    /**
     * Sets variables: an empty value removes one; a null value leaves a secret as it is (the form never gets the
     * secret back, so it sends null for "unchanged").
     */
    public synchronized void setEnvironment(Map<String, String> changes) {
        for (Map.Entry<String, String> change : changes.entrySet()) {
            String name = change.getKey();
            if (!NAME.matcher(name).matches()) {
                throw RunnerException.badRequest("Invalid variable name '" + name + "'");
            }
            String value = change.getValue();
            if (value == null) {
                continue;
            }
            boolean secret = isSecret(name);
            if (secret) {
                // a pasted key often carries spaces or a line break around it, which the provider rejects as an invalid key
                value = value.strip();
            }
            if (value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                throw RunnerException.badRequest("The value of " + name + " must be one line");
            }
            Map<String, String> target = secret ? secrets : plain;
            if (value.isEmpty()) {
                target.remove(name);
            } else {
                target.put(name, value);
            }
        }
        write();
    }

    /** The presets: name to the form values of a run configuration (field key to value, e.g. provider, TARGET_MODEL, limit). */
    public synchronized Map<String, Map<String, String>> models() {
        Map<String, Map<String, String>> out = new TreeMap<>();
        models.forEach((name, m) -> out.put(name, new LinkedHashMap<>(m)));
        return out;
    }

    /** Replaces every preset; a preset with no values is removed. */
    public synchronized void setModels(Map<String, Map<String, String>> all) {
        Map<String, Map<String, String>> next = new TreeMap<>();
        for (Map.Entry<String, Map<String, String>> entry : all.entrySet()) {
            String name = entry.getKey().strip();
            if (name.isEmpty() || name.length() > 100 || name.indexOf('\n') >= 0) {
                throw RunnerException.badRequest("Invalid preset name '" + entry.getKey() + "'");
            }
            Map<String, String> clean = new LinkedHashMap<>();
            if (entry.getValue() != null) {
                for (Map.Entry<String, String> field : entry.getValue().entrySet()) {
                    String value = field.getValue();
                    if (value == null) {
                        continue;
                    }
                    if (!NAME.matcher(field.getKey()).matches()) {
                        throw RunnerException.badRequest("Invalid field '" + field.getKey() + "' in " + name);
                    }
                    if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\0') >= 0) {
                        throw RunnerException.badRequest("The " + field.getKey() + " of " + name + " must be one line");
                    }
                    clean.put(field.getKey(), value.strip());
                }
            }
            if (!clean.isEmpty()) {
                next.put(name, clean);
            }
        }
        models.clear();
        models.putAll(next);
        write();
    }

    /** The preset the bench forms start from ("" for none); chosen on the Environment page. */
    public synchronized String activePreset() {
        return activePreset;
    }

    public synchronized void setActivePreset(String name) {
        String wanted = name == null ? "" : name.strip();
        activePreset = wanted;
        write();
    }

    private void write() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            MAPPER.writeValue(tmp.toFile(), new Stored(values, plain, models, activePreset));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
