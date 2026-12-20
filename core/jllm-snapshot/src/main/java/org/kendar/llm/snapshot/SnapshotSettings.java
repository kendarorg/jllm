package org.kendar.llm.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Which snapshot store is in force and how, as stored by an administrator:
 * <pre>
 * {"backend": "local|s3|restic",
 *  "local":  {"path": "/srv/jllm/snapshots"},
 *  "s3":     {"endpoint", "region", "bucket", "prefix", "accessKey", "secretKey": "env:NAME",
 *             "sessionToken": "env:NAME", "pathStyle": true},
 *  "restic": {"repository", "command": ["restic"], "env": {"AWS_SECRET_ACCESS_KEY": "env:NAME"}},
 *  "retention": {"keepLast": 50, "maxAgeDays": 30},
 *  "perStep": true}
 * </pre>
 * Secrets are {@code env:NAME} references, never the value: {@code s3.secretKey}, {@code s3.sessionToken}, and
 * every {@code restic.env} entry whose name says key, secret, token or password ({@code s3.accessKey} may be either).
 * The encryption key is never stored: it is the environment variable {@value #KEY_ENV} (32 bytes in base64), with
 * {@value #OLD_KEYS_ENV} (comma separated) for the keys that only decrypt. A local store without a key keeps a
 * generated one in a file next to the chats ({@code .snapshot-key}); S3 and restic refuse to start without one.
 */
public record SnapshotSettings(String backend, String localPath, S3 s3, Restic restic, SnapshotRetention retention,
                               boolean perStep) {

    public static final String KEY_ENV = "JLLM_SNAPSHOT_KEY";
    public static final String OLD_KEYS_ENV = "JLLM_SNAPSHOT_KEY_OLD";
    public static final Set<String> BACKENDS = Set.of(LocalSnapshotStore.BACKEND, S3SnapshotStore.BACKEND,
            ResticSnapshotStore.BACKEND);
    private static final Pattern ENV_REF = Pattern.compile("env:[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern SECRET_NAME = Pattern.compile("(?i).*(KEY|SECRET|TOKEN|PASSWORD|PASS).*");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

    public record S3(String endpoint, String region, String bucket, String prefix, String accessKey, String secretKey,
                     String sessionToken, boolean pathStyle) {
    }

    public record Restic(String repository, List<String> command, Map<String, String> env) {
    }

    /** The default: a local folder, per-step snapshots, the default retention. */
    public static final SnapshotSettings DEFAULT = new SnapshotSettings(LocalSnapshotStore.BACKEND, null, null, null,
            SnapshotRetention.DEFAULT, true);

    public Snapshots.Policy policy() {
        return new Snapshots.Policy(perStep, retention);
    }

    /**
     * Strict read.
     *
     * @throws IllegalArgumentException for an unknown field or backend, a missing required value, or a secret that is
     *                                  not an {@code env:NAME} reference
     */
    public static SnapshotSettings parse(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return DEFAULT;
        if (!n.isObject()) throw new IllegalArgumentException("snapshots must be an object");
        only(n, "snapshots", "backend", "local", "s3", "restic", "retention", "perStep");
        String backend = text(n, "backend");
        if (backend == null) backend = LocalSnapshotStore.BACKEND;
        if (!BACKENDS.contains(backend)) throw new IllegalArgumentException("Snapshot backend: local, s3 or restic");
        String localPath = null;
        if (n.has("local")) {
            only(n.path("local"), "snapshots.local", "path");
            localPath = text(n.path("local"), "path");
        }
        S3 s3 = null;
        if (n.has("s3")) {
            JsonNode s = n.path("s3");
            only(s, "snapshots.s3", "endpoint", "region", "bucket", "prefix", "accessKey", "secretKey", "sessionToken", "pathStyle");
            s3 = new S3(text(s, "endpoint"), text(s, "region"), text(s, "bucket"), text(s, "prefix"),
                    text(s, "accessKey"), secret(s, "secretKey"), secret(s, "sessionToken"), s.path("pathStyle").asBoolean(true));
            if (s3.endpoint() != null && !s3.endpoint().matches("https?://[^\\s]{1,500}")) {
                throw new IllegalArgumentException("snapshots.s3.endpoint must be an http(s) URL");
            }
        }
        Restic restic = null;
        if (n.has("restic")) {
            JsonNode r = n.path("restic");
            only(r, "snapshots.restic", "repository", "command", "env");
            List<String> command = new ArrayList<>();
            if (r.has("command")) {
                if (!r.path("command").isArray()) throw new IllegalArgumentException("snapshots.restic.command must be an array of words");
                r.path("command").forEach(w -> command.add(w.asText()));
            }
            Map<String, String> env = new LinkedHashMap<>();
            if (r.has("env")) {
                if (!r.path("env").isObject()) throw new IllegalArgumentException("snapshots.restic.env must be an object");
                var it = r.path("env").fields();
                while (it.hasNext()) {
                    var e = it.next();
                    if (!ENV_NAME.matcher(e.getKey()).matches()) {
                        throw new IllegalArgumentException("snapshots.restic.env: invalid variable name " + e.getKey());
                    }
                    String v = e.getValue().asText();
                    if (SECRET_NAME.matcher(e.getKey()).matches() && !ENV_REF.matcher(v).matches()) {
                        throw new IllegalArgumentException("snapshots.restic.env." + e.getKey() + " must be an env:NAME reference");
                    }
                    env.put(e.getKey(), v);
                }
            }
            restic = new Restic(text(r, "repository"), command, env);
        }
        SnapshotRetention retention = SnapshotRetention.DEFAULT;
        if (n.has("retention")) {
            JsonNode r = n.path("retention");
            only(r, "snapshots.retention", "keepLast", "maxAgeDays");
            retention = new SnapshotRetention(r.path("keepLast").asInt(retention.keepLast()),
                    r.path("maxAgeDays").asInt(retention.maxAgeDays()));
        }
        boolean perStep = n.path("perStep").asBoolean(true);
        SnapshotSettings out = new SnapshotSettings(backend, localPath, s3, restic, retention, perStep);
        out.requireBackendSettings();
        return out;
    }

    private void requireBackendSettings() {
        switch (backend) {
            case "s3" -> {
                if (s3 == null || s3.endpoint() == null || s3.bucket() == null || s3.accessKey() == null
                        || s3.secretKey() == null) {
                    throw new IllegalArgumentException("The s3 snapshot backend needs s3.endpoint, bucket, accessKey and secretKey");
                }
            }
            case "restic" -> {
                if (restic == null || restic.repository() == null) {
                    throw new IllegalArgumentException("The restic snapshot backend needs restic.repository");
                }
            }
            default -> {
            }
        }
    }

    public ObjectNode toJson() {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("backend", backend);
        if (localPath != null) n.putObject("local").put("path", localPath);
        if (s3 != null) {
            ObjectNode s = n.putObject("s3");
            putIf(s, "endpoint", s3.endpoint());
            putIf(s, "region", s3.region());
            putIf(s, "bucket", s3.bucket());
            putIf(s, "prefix", s3.prefix());
            putIf(s, "accessKey", s3.accessKey());
            putIf(s, "secretKey", s3.secretKey());
            putIf(s, "sessionToken", s3.sessionToken());
            s.put("pathStyle", s3.pathStyle());
        }
        if (restic != null) {
            ObjectNode r = n.putObject("restic");
            putIf(r, "repository", restic.repository());
            if (!restic.command().isEmpty()) {
                var a = r.putArray("command");
                restic.command().forEach(a::add);
            }
            if (!restic.env().isEmpty()) {
                ObjectNode e = r.putObject("env");
                restic.env().forEach(e::put);
            }
        }
        n.putObject("retention").put("keepLast", retention.keepLast()).put("maxAgeDays", retention.maxAgeDays());
        n.put("perStep", perStep);
        return n;
    }

    /**
     * Opens the store these settings name.
     *
     * @param defaultLocalRoot the folder of a local store without a path
     * @param defaultKeyFile   where a local store without {@value #KEY_ENV} keeps its generated key
     * @param env              environment lookup (the key and the {@code env:NAME} references)
     * @throws IllegalArgumentException when a referenced variable or the key is missing
     * @throws IOException              when the store cannot be set up (the restic repository cannot be created)
     */
    public WorkspaceSnapshotStore open(Path defaultLocalRoot, Path defaultKeyFile, Function<String, String> env)
            throws IOException {
        String key = env.apply(KEY_ENV);
        List<String> old = Arrays.stream(String.valueOf(env.apply(OLD_KEYS_ENV) == null ? "" : env.apply(OLD_KEYS_ENV))
                .split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        SnapshotKeys keys;
        if (key != null && !key.isBlank()) {
            keys = SnapshotKeys.of(key, old);
        } else if (backend.equals(LocalSnapshotStore.BACKEND)) {
            keys = SnapshotKeys.loadOrCreate(defaultKeyFile);
        } else {
            throw new IllegalArgumentException("The " + backend + " snapshot store needs the encryption key in " + KEY_ENV
                    + " (32 random bytes in base64)");
        }
        return switch (backend) {
            case "s3" -> new S3SnapshotStore(new S3Config(s3.endpoint(), s3.region(), s3.bucket(), s3.prefix(),
                    resolve(s3.accessKey(), env, "s3.accessKey"), resolve(s3.secretKey(), env, "s3.secretKey"),
                    s3.sessionToken() == null ? null : resolve(s3.sessionToken(), env, "s3.sessionToken"),
                    s3.pathStyle(), null, null), keys);
            case "restic" -> {
                Map<String, String> e = new LinkedHashMap<>();
                restic.env().forEach((k, v) -> e.put(k, resolve(v, env, "restic.env." + k)));
                yield new ResticSnapshotStore(restic.repository(), e, keys,
                        new ResticRunner(restic.command(), Duration.ofMinutes(30))).initIfMissing();
            }
            default -> new LocalSnapshotStore(localPath == null ? defaultLocalRoot : Path.of(localPath), keys);
        };
    }

    /** The value of an {@code env:NAME} reference, or the literal. */
    static String resolve(String v, Function<String, String> env, String what) {
        if (v == null || !ENV_REF.matcher(v).matches()) return v;
        String r = env.apply(v.substring(4));
        if (r == null || r.isEmpty()) throw new IllegalArgumentException(what + ": the variable " + v.substring(4) + " is not set");
        return r;
    }

    private static void only(JsonNode n, String where, String... fields) {
        if (!n.isObject()) throw new IllegalArgumentException(where + " must be an object");
        List<String> ok = List.of(fields);
        n.fieldNames().forEachRemaining(k -> {
            if (!ok.contains(k)) throw new IllegalArgumentException(where + " has no field '" + k + "'");
        });
    }

    private static String text(JsonNode n, String f) {
        JsonNode v = n.path(f);
        return v.isMissingNode() || v.isNull() || v.asText().isBlank() ? null : v.asText().strip();
    }

    private static String secret(JsonNode n, String f) {
        String v = text(n, f);
        if (v != null && !ENV_REF.matcher(v).matches()) {
            throw new IllegalArgumentException("snapshots.s3." + f + " must be an env:NAME reference, never the secret");
        }
        return v;
    }

    private static void putIf(ObjectNode n, String f, String v) {
        if (v != null) n.put(f, v);
    }
}
