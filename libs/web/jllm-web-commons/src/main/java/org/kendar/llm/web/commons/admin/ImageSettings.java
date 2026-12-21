package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.RoleSandbox;
import org.kendar.llm.harness.sandbox.SandboxKind;
import org.kendar.llm.harness.sandbox.ScriptImage;
import org.kendar.llm.harness.settings.SettingsSink;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The container images an admin allows for the sandbox, in the host section {@value #SECTION} of the stored settings:
 * {@code {"images": [{"name", "image", "digest", "mode"}]}}, plus an optional {@code "scriptImage"}: the image of the dedicated container of the container script strategy of {@code run_js} (see {@link ScriptImage}; empty: the scripts run in the chat's sandbox container). {@code mode} is {@code isolated} (hardened profile, for
 * {@code docker-isolated} roles) or {@code exposed} (standard profile with network, for {@code docker-open} roles). The
 * {@code digest} ({@code sha256:...}) is optional: without one the entry is a bare tag, which the admin UI warns about
 * because a tag can move. A role picks entries by name ({@link RoleSandbox#images()}), with a default; users have no
 * switch in a chat. Only admins edit this list.
 */
public final class ImageSettings {

    public static final String SECTION = SettingsSink.HOST_PREFIX + "sandboxImages";
    public static final String ISOLATED = "isolated";
    public static final String EXPOSED = "exposed";
    private static final Pattern NAME = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final Pattern REFERENCE = ScriptImage.REFERENCE;
    private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    private static final int MAX_IMAGES = 100;

    /** One allowed image as stored; {@code digest} is null for a bare tag. */
    public record Entry(String name, String image, String digest, String mode) {

        /** What docker is asked for: {@code image@digest} when pinned, else the image as written. */
        public String reference() {
            return digest == null || image.contains("@") ? image : image + "@" + digest;
        }

        /** True when the reference carries a digest, so it cannot move. */
        public boolean pinned() {
            return reference().contains("@sha256:");
        }
    }

    /** The parsed section. */
    public record Config(List<Entry> images, String scriptImage) {
        public static final Config NONE = new Config(List.of(), null);

        public Optional<Entry> find(String name) {
            return images.stream().filter(e -> e.name().equals(name)).findFirst();
        }

        public ObjectNode toJson() {
            ObjectNode n = JsonNodeFactory.instance.objectNode();
            ArrayNode a = n.putArray("images");
            if (scriptImage != null) n.put("scriptImage", scriptImage);
            for (Entry e : images) {
                ObjectNode o = a.addObject();
                o.put("name", e.name());
                o.put("image", e.image());
                if (e.digest() != null) o.put("digest", e.digest());
                o.put("mode", e.mode());
            }
            return n;
        }
    }

    private final SettingsSink sink;

    /** @param sink the stored settings; null: the list is empty and not editable */
    public ImageSettings(SettingsSink sink) {
        this.sink = sink;
    }

    public boolean editable() {
        return sink != null;
    }

    /**
     * The image the scripts of the container strategy of {@code run_js} run in (a {@link ScriptImage} for the plugin);
     * null when none is set: the scripts then run in the chat's sandbox container.
     */
    public String scriptImage() {
        return current().scriptImage();
    }

    /** The list in force; a stored value that cannot be read counts as empty. */
    public Config current() {
        Optional<JsonNode> stored = sink == null ? Optional.empty() : sink.get(SECTION);
        if (stored.isEmpty()) return Config.NONE;
        try {
            return parse(stored.get());
        } catch (IllegalArgumentException e) {
            return Config.NONE;
        }
    }

    /** The mode a sandbox kind needs; null for a kind that is not a container. */
    public static String modeOf(SandboxKind kind) {
        return kind == SandboxKind.DOCKER_ISOLATED ? ISOLATED : kind == SandboxKind.DOCKER_OPEN ? EXPOSED : null;
    }

    /**
     * Strict read.
     *
     * @throws IllegalArgumentException for an invalid name, image, digest or mode, or a duplicate name
     */
    public static Config parse(JsonNode n) {
        if (n == null || !n.isObject()) throw new IllegalArgumentException("images must be an object {images}");
        n.fieldNames().forEachRemaining(k -> {
            if (!k.equals("images") && !k.equals("scriptImage")) throw new IllegalArgumentException("images has no field '" + k + "'");
        });
        JsonNode list = n.path("images");
        if (!list.isMissingNode() && !list.isArray()) throw new IllegalArgumentException("'images' must be an array");
        if (list.size() > MAX_IMAGES) throw new IllegalArgumentException("At most " + MAX_IMAGES + " images");
        Map<String, Entry> out = new LinkedHashMap<>();
        for (JsonNode h : list) {
            if (!h.isObject()) throw new IllegalArgumentException("each image must be an object");
            h.fieldNames().forEachRemaining(k -> {
                if (!List.of("name", "image", "digest", "mode").contains(k)) {
                    throw new IllegalArgumentException("an image has no field '" + k + "'");
                }
            });
            String name = text(h, "name");
            if (name == null || !NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Image name: 1-64 of a-z, 0-9, '_' and '-'");
            }
            String image = text(h, "image");
            if (image == null || !REFERENCE.matcher(image).matches()) {
                throw new IllegalArgumentException("Image '" + name + "': the image must look like repo/name:tag or repo/name@sha256:...");
            }
            String digest = text(h, "digest");
            if (digest != null && !DIGEST.matcher(digest).matches()) {
                throw new IllegalArgumentException("Image '" + name + "': the digest must be sha256: and 64 hex digits");
            }
            if (digest != null && image.contains("@")) {
                throw new IllegalArgumentException("Image '" + name + "': the image already has a digest, leave 'digest' out");
            }
            String mode = text(h, "mode");
            if (!ISOLATED.equals(mode) && !EXPOSED.equals(mode)) {
                throw new IllegalArgumentException("Image '" + name + "': the mode must be isolated or exposed");
            }
            if (out.put(name, new Entry(name, image, digest, mode)) != null) {
                throw new IllegalArgumentException("Image '" + name + "' is listed twice");
            }
        }
        String script = text(n, "scriptImage");
        if (script != null && !ScriptImage.valid(script)) {
            throw new IllegalArgumentException("The script image must look like repo/name:tag or repo/name@sha256:...");
        }
        return new Config(List.copyOf(out.values()), script);
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.path(key);
        if (v.isMissingNode() || v.isNull() || (v.isTextual() && v.asText().isBlank())) return null;
        if (!v.isTextual()) throw new IllegalArgumentException("'" + key + "' must be text");
        return v.asText().strip();
    }

    /**
     * Stores the list.
     *
     * @param inUse the mode each image used by a role must keep, by name: removing one or changing its mode is refused
     * @throws IllegalArgumentException for an invalid list, or one that drops or re-modes an image a role uses
     * @throws IllegalStateException    when there is no settings sink
     */
    public Config put(JsonNode json, Map<String, String> inUse) {
        if (sink == null) throw new IllegalStateException("The allowed images are read-only: no settings store");
        Config next = parse(json);
        for (var used : inUse.entrySet()) {
            Optional<Entry> e = next.find(used.getKey());
            if (e.isEmpty()) {
                throw new IllegalArgumentException("Image '" + used.getKey() + "' is used by a role: change that role first");
            }
            if (!e.get().mode().equals(used.getValue())) {
                throw new IllegalArgumentException("Image '" + used.getKey() + "' is used by a role that needs mode " + used.getValue());
            }
        }
        sink.put(SECTION, next.toJson());
        return next;
    }

    /**
     * Whether a role's sandbox only names listed images of the mode its kind needs, and a listed default.
     *
     * @throws IllegalArgumentException when an image is not on the allowed list or has the wrong mode
     */
    public void check(RoleSandbox rs) {
        Config c = current();
        String mode = modeOf(rs.kind());
        for (String name : rs.images()) {
            Entry e = c.find(name).orElseThrow(() -> new IllegalArgumentException(
                    "Image '" + name + "' is not on the list of allowed images"));
            if (!e.mode().equals(mode)) {
                throw new IllegalArgumentException("Image '" + name + "' has mode " + e.mode() + ": a "
                        + rs.kind().wire() + " role needs mode " + mode);
            }
        }
    }

    /**
     * The image a chat of the role gets: the reference of the role's default, pinned by its digest.
     *
     * @return null when the role names no image (the configured default image applies)
     * @throws IllegalStateException when the role's default is not on the list, or has the wrong mode: the chat does
     *                               not start with an image nobody allowed
     */
    public String resolve(RoleSandbox rs) {
        String name = rs.chosenImage();
        if (name == null) return null;
        try {
            check(rs);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        return current().find(name).orElseThrow().reference();
    }

    /** Names of the images roles use, with the mode their kind needs. */
    public static Map<String, String> inUse(List<org.kendar.llm.harness.identity.Role> roles) {
        Map<String, String> out = new LinkedHashMap<>();
        for (var r : roles) {
            for (String i : r.sandbox().images()) out.put(i, modeOf(r.sandbox().kind()));
        }
        return out;
    }

    /** The list for the admin UI: each entry with whether it is pinned and which roles use it. */
    public ObjectNode view(List<org.kendar.llm.harness.identity.Role> roles) {
        ObjectNode out = current().toJson();
        ArrayNode a = (ArrayNode) out.get("images");
        for (JsonNode n : a) {
            ObjectNode o = (ObjectNode) n;
            Entry e = current().find(o.get("name").asText()).orElseThrow();
            o.put("reference", e.reference());
            o.put("pinned", e.pinned());
            ArrayNode used = o.putArray("roles");
            roles.stream().filter(r -> r.sandbox().images().contains(e.name())).forEach(r -> used.add(r.name()));
        }
        String script = scriptImage();
        if (script != null) out.put("scriptImagePinned", script.contains("@sha256:"));
        out.put("editable", editable());
        return out;
    }
}
