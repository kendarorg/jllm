package org.kendar.llm.harness.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.SandboxKind;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The sandbox an admin gives a role, kept as the {@code sandbox} key of the role settings:
 * {@code {"kind": ..., "scope": ..., "network": ..., "localFallback": ..., "limits": {...}, "cleanup": {...}}}. Null
 * container fields keep the configured defaults.
 *
 * @param kind          none (default), shared-local (confined host processes), docker-isolated (hardened container) or
 *                      docker-open (standard container)
 * @param scope         docker: {@code chat} (one container per chat) or {@code user} (one per user)
 * @param network       docker-isolated: {@code none} or {@code default}; shared-local: {@code none} (default) or
 *                      {@code default} (network granted; {@code false} and {@code true} are read the same); ignored for
 *                      the other kinds
 * @param localFallback docker kinds: when docker is unavailable the chat may continue in a {@code shared-local}
 *                      sandbox (never on the plain host); default false
 * @param limits        docker kinds: resource limits of the container; null: the configured defaults
 * @param cleanup       docker kinds: what happens to the idle container and its backups; null: the configured defaults
 * @param images        docker kinds: names of the entries of the admin's allowed-image list the role may use (all of
 *                      the mode of the kind: isolated for {@code docker-isolated}, exposed for {@code docker-open});
 *                      empty: the configured default image
 * @param defaultImage  docker kinds: the one of {@code images} every chat gets (a user has no switch); null with one
 *                      image: that image
 * @param scopes        docker kinds: the scopes ({@code chat}, {@code user}) the role allows. Empty: only {@code scope}
 *                      (null: the configured default), no choice. One: that one, chosen automatically. Several: each user
 *                      picks one, {@code scope} being what they get until they do
 * @param downloadBackups docker kinds: the users of the role may download their own workspace backups (an admin grants
 *                      it; the download endpoint serves only the caller's own archives)
 */
public record RoleSandbox(SandboxKind kind, String scope, String network, boolean localFallback, Limits limits,
                          Cleanup cleanup, java.util.List<String> images, String defaultImage,
                          java.util.List<String> scopes, boolean downloadBackups) {

    private static final Pattern IMAGE_NAME = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final int MAX_IMAGES = 50;

    private static final Pattern MEMORY = Pattern.compile("[1-9][0-9]{0,9}[kmgKMG]?");
    private static final Pattern CPUS = Pattern.compile("(0?\\.[0-9]{1,2}|[1-9][0-9]{0,2}(\\.[0-9]{1,2})?)");
    private static final java.util.Set<String> ACTIONS = java.util.Set.of("stop", "backup-remove", "remove");

    /** Container limits; a null field keeps the configured default. {@code memory} like {@code 512m}, {@code cpus} like {@code 1.5}. */
    public record Limits(String memory, String cpus, Integer pidsLimit) {
        public Limits {
            memory = blank(memory);
            cpus = blank(cpus);
            if (memory != null && !MEMORY.matcher(memory).matches()) {
                throw new IllegalArgumentException("sandbox limits.memory must look like 512m or 2g");
            }
            if (cpus != null && !CPUS.matcher(cpus).matches()) {
                throw new IllegalArgumentException("sandbox limits.cpus must be a number like 0.5 or 2");
            }
            if (pidsLimit != null && (pidsLimit < 8 || pidsLimit > 65_536)) {
                throw new IllegalArgumentException("sandbox limits.pidsLimit must be between 8 and 65536");
            }
        }

        boolean empty() {
            return memory == null && cpus == null && pidsLimit == null;
        }
    }

    /**
     * Clean-up policy of the role; a null field keeps the configured default.
     *
     * @param idleMinutes       inactivity after which {@code action} applies; 0 = never
     * @param action            {@code stop}, {@code backup-remove} or {@code remove}
     * @param retentionDays     days a backup is kept; 0 = forever
     * @param maxWorkspaceBytes quota of the workspace (checked at backup and by the sweep); 0 = none
     * @param maxImageBytes     largest {@code docker commit} image kept; over it only the zip is kept; 0 = none
     * @param keepImages        backup images kept besides the newest one; 0 = only the newest
     */
    public record Cleanup(Integer idleMinutes, String action, Integer retentionDays, Long maxWorkspaceBytes,
                          Long maxImageBytes, Integer keepImages) {
        public Cleanup {
            action = blank(action) == null ? null : action.trim().toLowerCase(Locale.ROOT).replace('+', '-');
            if (action != null && !ACTIONS.contains(action)) {
                throw new IllegalArgumentException("sandbox cleanup.action must be stop, backup-remove or remove");
            }
            if (idleMinutes != null && (idleMinutes < 0 || idleMinutes > 5_256_000)) {
                throw new IllegalArgumentException("sandbox cleanup.idleMinutes must be 0 or more (0 = never)");
            }
            if (retentionDays != null && (retentionDays < 0 || retentionDays > 36_500)) {
                throw new IllegalArgumentException("sandbox cleanup.retentionDays must be 0 or more (0 = forever)");
            }
            if (maxWorkspaceBytes != null && maxWorkspaceBytes < 0) {
                throw new IllegalArgumentException("sandbox cleanup.maxWorkspaceBytes must be 0 or more (0 = no limit)");
            }
            if (maxImageBytes != null && maxImageBytes < 0) {
                throw new IllegalArgumentException("sandbox cleanup.maxImageBytes must be 0 or more (0 = no limit)");
            }
            if (keepImages != null && (keepImages < 0 || keepImages > 100)) {
                throw new IllegalArgumentException("sandbox cleanup.keepImages must be 0 to 100 (0 = only the newest)");
            }
        }

        boolean empty() {
            return idleMinutes == null && action == null && retentionDays == null && maxWorkspaceBytes == null
                    && maxImageBytes == null && keepImages == null;
        }

        /** The configured clean-up with this role's fields on top. */
        public HarnessConfig.Cleanup over(HarnessConfig.Cleanup d) {
            return new HarnessConfig.Cleanup(idleMinutes != null ? idleMinutes : d.idleMinutes(),
                    action != null ? action : d.action(), retentionDays != null ? retentionDays : d.retentionDays(),
                    maxWorkspaceBytes != null ? maxWorkspaceBytes : d.maxWorkspaceBytes(),
                    maxImageBytes != null ? maxImageBytes : d.maxImageBytes(),
                    keepImages != null ? keepImages : d.keepImages());
        }
    }

    private static String blank(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    public static final RoleSandbox NONE = new RoleSandbox(SandboxKind.NONE, null, null, false, null, null, null, null,
            null, false);

    public RoleSandbox {
        kind = kind == null ? SandboxKind.NONE : kind;
        scope = kind.docker() ? check("scope", scope, "chat", "user") : null;
        downloadBackups = kind.docker() && downloadBackups;
        scopes = kind.docker() && scopes != null ? scopes.stream().map(v -> check("scopes", v, "chat", "user"))
                .filter(java.util.Objects::nonNull).distinct().toList() : java.util.List.of();
        if (scopes.size() == 1) {
            scope = scopes.get(0); // one allowed scope is chosen automatically
            scopes = java.util.List.of();
        } else if (!scopes.isEmpty()) {
            if (scope == null) scope = scopes.contains("chat") ? "chat" : scopes.get(0);
            if (!scopes.contains(scope)) throw new IllegalArgumentException("sandbox scope '" + scope + "' is not one of the allowed scopes");
        }
        network = kind == SandboxKind.DOCKER_ISOLATED ? check("network", network, "none", "default")
                : kind == SandboxKind.SHARED_LOCAL ? check("network", bool(network), "none", "default") : null;
        localFallback = kind.docker() && localFallback;
        limits = kind.docker() && limits != null && !limits.empty() ? limits : null;
        cleanup = kind.docker() && cleanup != null && !cleanup.empty() ? cleanup : null;
        images = kind.docker() && images != null ? images.stream().map(RoleSandbox::blank).filter(java.util.Objects::nonNull)
                .distinct().toList() : java.util.List.of();
        defaultImage = kind.docker() && !images.isEmpty() ? blank(defaultImage) : null;
        if (images.size() > MAX_IMAGES) throw new IllegalArgumentException("sandbox images: at most " + MAX_IMAGES);
        for (String i : images) {
            if (!IMAGE_NAME.matcher(i).matches()) {
                throw new IllegalArgumentException("sandbox images: '" + i + "' is not an image name of the allowed list");
            }
        }
        if (defaultImage != null && !images.contains(defaultImage)) {
            throw new IllegalArgumentException("sandbox defaultImage '" + defaultImage + "' is not one of the role's images");
        }
        if (images.size() > 1 && defaultImage == null) {
            throw new IllegalArgumentException("sandbox defaultImage is needed when the role has several images");
        }
    }

    /** The name of the image a chat of this role gets; null: no allowed image configured, the configured default. */
    public String chosenImage() {
        return images.isEmpty() ? null : defaultImage != null ? defaultImage : images.get(0);
    }

    /** The same sandbox with these allowed images and default. */
    public RoleSandbox withImages(java.util.List<String> names, String defaultName) {
        return new RoleSandbox(kind, scope, network, localFallback, limits, cleanup, names, defaultName, scopes,
                downloadBackups);
    }

    /** The same sandbox with these allowed scopes (see {@link #scopes}) and the default among them. */
    public RoleSandbox withScopes(java.util.List<String> allowed, String defaultScope) {
        return new RoleSandbox(kind, defaultScope, network, localFallback, limits, cleanup, images, defaultImage, allowed,
                downloadBackups);
    }

    /** The same sandbox with the download permission set. */
    public RoleSandbox withDownloadBackups(boolean allowed) {
        return new RoleSandbox(kind, scope, network, localFallback, limits, cleanup, images, defaultImage, scopes, allowed);
    }

    /**
     * The sandbox of a user who picked {@code chosen} among the allowed scopes; an unknown or not allowed choice (and
     * null) keeps the role's scope.
     */
    public RoleSandbox forUserChoice(String chosen) {
        if (chosen == null || !kind.docker() || !allowedScopes().contains(chosen) || chosen.equals(scope)) return this;
        return new RoleSandbox(kind, chosen, network, localFallback, limits, cleanup, images, defaultImage,
                scopes.isEmpty() ? java.util.List.of() : scopes, downloadBackups);
    }

    /** The scopes a user may pick from: the allowed list, else the scope alone (none when the configured default applies). */
    public java.util.List<String> allowedScopes() {
        return !scopes.isEmpty() ? scopes : scope != null ? java.util.List.of(scope) : java.util.List.of();
    }

    /** Whether the users of the role choose their own scope (several are allowed). */
    public boolean userChooses() {
        return scopes.size() > 1;
    }

    private static String bool(String v) {
        if (v == null) return null;
        return switch (v.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> "default";
            case "false" -> "none";
            default -> v;
        };
    }

    /** True when a shared-local sandbox gives the role network access. */
    public boolean networkGranted() {
        return kind == SandboxKind.SHARED_LOCAL && "default".equals(network);
    }

    /** The container profile this sandbox implies ({@code hardened} or {@code standard}); null when not docker. */
    public String profile() {
        return kind.profile();
    }

    private static String check(String what, String v, String a, String b) {
        if (v == null || v.isBlank()) return null;
        String s = v.trim().toLowerCase(java.util.Locale.ROOT);
        if (!s.equals(a) && !s.equals(b)) throw new IllegalArgumentException("sandbox " + what + " must be " + a + " or " + b);
        return s;
    }

    public static RoleSandbox of(String kind, String scope, String network, boolean localFallback, Limits limits,
                                 Cleanup cleanup) {
        return new RoleSandbox(SandboxKind.parse(kind), scope, network, localFallback, limits, cleanup, null, null, null,
                false);
    }

    /** The settings value: {@code {"kind": ..., "scope": ..., "network": ..., "localFallback": ...}} (null fields left out). */
    public ObjectNode toJson() {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("kind", kind.wire());
        if (scope != null) n.put("scope", scope);
        if (!scopes.isEmpty()) {
            var a = n.putArray("scopes");
            scopes.forEach(a::add);
        }
        if (downloadBackups) n.put("downloadBackups", true);
        if (network != null) n.put("network", network);
        if (localFallback) n.put("localFallback", true);
        if (limits != null) {
            ObjectNode l = n.putObject("limits");
            if (limits.memory() != null) l.put("memory", limits.memory());
            if (limits.cpus() != null) l.put("cpus", limits.cpus());
            if (limits.pidsLimit() != null) l.put("pidsLimit", limits.pidsLimit());
        }
        if (cleanup != null) {
            ObjectNode c = n.putObject("cleanup");
            if (cleanup.idleMinutes() != null) c.put("idleMinutes", cleanup.idleMinutes());
            if (cleanup.action() != null) c.put("action", cleanup.action());
            if (cleanup.retentionDays() != null) c.put("retentionDays", cleanup.retentionDays());
            if (cleanup.maxWorkspaceBytes() != null) c.put("maxWorkspaceBytes", cleanup.maxWorkspaceBytes());
            if (cleanup.maxImageBytes() != null) c.put("maxImageBytes", cleanup.maxImageBytes());
            if (cleanup.keepImages() != null) c.put("keepImages", cleanup.keepImages());
        }
        if (!images.isEmpty()) {
            var a = n.putArray("images");
            images.forEach(a::add);
            if (defaultImage != null) n.put("defaultImage", defaultImage);
        }
        return n;
    }

    /**
     * Strict read of a settings value.
     *
     * @throws IllegalArgumentException when it is not an object or a field is invalid
     */
    public static RoleSandbox parse(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return NONE;
        if (!n.isObject()) throw new IllegalArgumentException("'sandbox' must be an object {kind, scope, network, localFallback, limits, cleanup}");
        JsonNode lf = n.path("localFallback");
        if (!lf.isMissingNode() && !lf.isNull() && !lf.isBoolean()) {
            throw new IllegalArgumentException("sandbox localFallback must be true or false");
        }
        JsonNode dl = n.path("downloadBackups");
        if (!dl.isMissingNode() && !dl.isNull() && !dl.isBoolean()) {
            throw new IllegalArgumentException("sandbox downloadBackups must be true or false");
        }
        java.util.List<String> scopes = parseNames(n.path("scopes"), "scopes");
        return of(n.path("kind").asText(null), n.path("scope").asText(null), n.path("network").asText(null),
                lf.asBoolean(false), parseLimits(n.path("limits")), parseCleanup(n.path("cleanup")))
                .withImages(parseImages(n.path("images")), text(n, "defaultImage", "defaultImage"))
                .withScopes(scopes, n.path("scope").asText(null)).withDownloadBackups(dl.asBoolean(false));
    }

    private static java.util.List<String> parseNames(JsonNode n, String what) {
        if (n.isMissingNode() || n.isNull()) return java.util.List.of();
        if (!n.isArray()) throw new IllegalArgumentException("sandbox " + what + " must be a list");
        var out = new java.util.ArrayList<String>();
        for (JsonNode i : n) {
            if (!i.isTextual()) throw new IllegalArgumentException("sandbox " + what + " must be a list of names");
            out.add(i.asText());
        }
        return out;
    }

    private static java.util.List<String> parseImages(JsonNode n) {
        if (n.isMissingNode() || n.isNull()) return java.util.List.of();
        if (!n.isArray()) throw new IllegalArgumentException("sandbox images must be a list of image names");
        var out = new java.util.ArrayList<String>();
        for (JsonNode i : n) {
            if (!i.isTextual()) throw new IllegalArgumentException("sandbox images must be a list of image names");
            out.add(i.asText());
        }
        return out;
    }

    private static Limits parseLimits(JsonNode n) {
        if (n.isMissingNode() || n.isNull()) return null;
        if (!n.isObject()) throw new IllegalArgumentException("sandbox limits must be an object {memory, cpus, pidsLimit}");
        known(n, "limits", "memory", "cpus", "pidsLimit");
        return new Limits(text(n, "limits.memory", "memory"), text(n, "limits.cpus", "cpus"),
                integer(n, "limits.pidsLimit", "pidsLimit"));
    }

    private static Cleanup parseCleanup(JsonNode n) {
        if (n.isMissingNode() || n.isNull()) return null;
        if (!n.isObject()) throw new IllegalArgumentException("sandbox cleanup must be an object");
        known(n, "cleanup", "idleMinutes", "action", "retentionDays", "maxWorkspaceBytes", "maxImageBytes", "keepImages");
        return new Cleanup(integer(n, "cleanup.idleMinutes", "idleMinutes"), text(n, "cleanup.action", "action"),
                integer(n, "cleanup.retentionDays", "retentionDays"), number(n, "cleanup.maxWorkspaceBytes", "maxWorkspaceBytes"),
                number(n, "cleanup.maxImageBytes", "maxImageBytes"),
                integer(n, "cleanup.keepImages", "keepImages"));
    }

    private static void known(JsonNode n, String what, String... keys) {
        var allowed = java.util.Set.of(keys);
        n.fieldNames().forEachRemaining(k -> {
            if (!allowed.contains(k)) throw new IllegalArgumentException("sandbox " + what + " has no field '" + k + "'");
        });
    }

    private static String text(JsonNode n, String what, String key) {
        JsonNode v = n.path(key);
        if (v.isMissingNode() || v.isNull()) return null;
        if (!v.isTextual() && !v.isNumber()) throw new IllegalArgumentException("sandbox " + what + " must be text");
        return v.asText();
    }

    private static Integer integer(JsonNode n, String what, String key) {
        JsonNode v = n.path(key);
        if (v.isMissingNode() || v.isNull() || (v.isTextual() && v.asText().isBlank())) return null;
        if (!v.isInt()) throw new IllegalArgumentException("sandbox " + what + " must be a whole number");
        return v.asInt();
    }

    private static Long number(JsonNode n, String what, String key) {
        JsonNode v = n.path(key);
        if (v.isMissingNode() || v.isNull() || (v.isTextual() && v.asText().isBlank())) return null;
        if (!v.isIntegralNumber() || !v.canConvertToLong()) {
            throw new IllegalArgumentException("sandbox " + what + " must be a whole number of bytes");
        }
        return v.asLong();
    }

    /** Lenient read of a settings value: absent or invalid is {@link #NONE} (a bad stored value must not stop the server). */
    public static RoleSandbox of(JsonNode n) {
        try {
            return parse(n);
        } catch (IllegalArgumentException e) {
            return NONE;
        }
    }
}
