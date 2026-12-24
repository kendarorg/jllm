package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.SettingsSink;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The id of this JLLM deployment, in the host section {@value #SECTION} of the stored settings:
 * {@code {"id": "<id>"}}. Two installations (for example staging and production, or two unrelated teams) that happen
 * to point their sandbox at the <em>same</em> Docker host would otherwise be indistinguishable to the sandbox: chat
 * and user ids are opaque strings each installation assigns on its own, so two installations can hand out the same
 * one (small sequential ids, or a shared SSO user id). This id is mixed into every sandbox container and volume name
 * and carried as the {@code jllm.installation} label, so that:
 * <ul>
 *     <li>a chat or user id that collides with another installation's never produces the same container/volume
 *     name ({@code RemoteExecSandboxExecutor}, {@code Placement.scoped});</li>
 *     <li>the orphan sweep ({@code ContainerRegistry.sweepHost}) never removes a container of another
 *     installation, whatever its owner id looks like.</li>
 * </ul>
 * Generated once (a fresh random id) and stored the first time it is read when there is a settings store and none is
 * stored yet, so a new install needs no admin action; an existing deployment can set its own id (for example to match
 * one already in use when joining a Docker host that already serves another installation).
 */
public final class InstallationSettings {

    public static final String SECTION = SettingsSink.HOST_PREFIX + "installation";
    private static final Pattern ID = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SettingsSink sink;
    /** Used only when there is no settings store: generated once, kept for the life of the process. */
    private volatile String fallback;

    /** @param sink the stored settings; null: the id is generated once per process and never persisted */
    public InstallationSettings(SettingsSink sink) {
        this.sink = sink;
    }

    public boolean editable() {
        return sink != null;
    }

    /**
     * This deployment's id: the stored one, or a freshly generated one stored on first read (when there is a
     * settings store), or generated once for the process (when there is none). Stable until an admin changes it.
     */
    public String current() {
        if (sink == null) {
            String f = fallback;
            if (f == null) {
                synchronized (this) {
                    f = fallback;
                    if (f == null) fallback = f = generate();
                }
            }
            return f;
        }
        Optional<JsonNode> stored = sink.get(SECTION);
        String id = stored.map(InstallationSettings::text).orElse(null);
        if (id != null && ID.matcher(id).matches()) return id;
        String generated = generate();
        try {
            sink.put(SECTION, json(generated));
        } catch (RuntimeException e) { // boundary: used for this read, stored again on the next one
            return generated;
        }
        return generated;
    }

    /**
     * Sets this deployment's id.
     *
     * @throws IllegalArgumentException for an invalid id
     * @throws IllegalStateException    when there is no settings store
     */
    public String put(String id) {
        if (sink == null) throw new IllegalStateException("The installation id is read-only: no settings store");
        String stripped = id == null ? null : id.strip();
        if (stripped == null || !ID.matcher(stripped).matches()) {
            throw new IllegalArgumentException("Installation id: 1-64 of a-z, 0-9, '_' and '-'");
        }
        sink.put(SECTION, json(stripped));
        return stripped;
    }

    private static String generate() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return "i" + HexFormat.of().formatHex(b);
    }

    private static ObjectNode json(String id) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("id", id);
        return n;
    }

    private static String text(JsonNode n) {
        JsonNode v = n.path("id");
        return v.isTextual() && !v.asText().isBlank() ? v.asText().strip() : null;
    }
}
