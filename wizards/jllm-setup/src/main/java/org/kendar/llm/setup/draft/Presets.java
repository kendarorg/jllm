package org.kendar.llm.setup.draft;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.group.StartGroup;
import org.kendar.llm.web.commons.auth.PasswordHasher;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ready-made drafts for the start screen: two command-line and two web setups. jllm runs on the host in each (not in a
 * container); {@code run_js} runs in process (GraalJS). The web presets hold three demo users whose passwords are in
 * the description: change them before the server is reachable by anyone else.
 */
public final class Presets {

    /**
     * @param id          the key of the start request
     * @param label       one line for the start screen
     * @param description what the preset sets
     * @param ui          {@code cli} or {@code web}
     * @param level       the security level of group 0
     */
    public record Preset(String id, String label, String description, String ui, String level) {
    }

    /** Every tool name except {@code run_js}: a deny rule without argument pattern also hides the tool from the model. */
    static final String ALL_BUT_RUN_JS = "^(?!run_js$).*";
    static final String DEVELOPER = "developer";
    static final String GUEST = "guest";

    public static final List<Preset> ALL = List.of(
            new Preset("cli-open", "Command line, fully open",
                    "Local sandbox (commands run as your user on this machine), every tool, run_js in process.",
                    "cli", "quick"),
            new Preset("cli-runjs", "Command line, run_js cage in process",
                    "Every tool but run_js is denied, also for the calls a script makes. Scripts run in process (GraalJS).",
                    "cli", "standard"),
            new Preset("web-open", "Web, fully open, three users",
                    "Users admin / admin123, developer / developer123 (every tool, shared-local sandbox on the host), "
                            + "guest / guest123 (run_js only, in process). File store, password sign-in.",
                    "web", "quick"),
            new Preset("web-hardened", "Web, hardened without AppArmor, three users",
                    "Hardened level (no AppArmor profile). Users admin / admin123, developer / developer123 (every tool, "
                            + "docker-isolated sandbox, no network), guest / guest123 (run_js only, in process). "
                            + "jllm runs on the host; the developer sandbox needs Docker.",
                    "web", "hardened"));

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Presets() {
    }

    public static Preset find(String id) {
        return ALL.stream()
                .filter(preset -> preset.id().equals(id))
                .findFirst()
                .orElseThrow(() -> SetupException.badRequest("Unknown preset: " + id));
    }

    /** The settings sections, roles and users of a preset. */
    static StartSources.Loaded load(Preset preset) {
        Map<String, JsonNode> sections = new LinkedHashMap<>();
        ObjectNode plugins = MAPPER.createObjectNode();
        plugins.putObject("js").put("enabled", true);
        sections.put("plugins", plugins);
        return switch (preset.id()) {
            case "cli-open" -> {
                sections.put("sandbox", MAPPER.createObjectNode().put("backend", "local"));
                yield new StartSources.Loaded(origin(preset), sections);
            }
            case "cli-runjs" -> {
                sections.put("sandbox", MAPPER.createObjectNode().put("backend", "local"));
                ObjectNode permissions = MAPPER.createObjectNode();
                permissions.putArray("deny").add(ALL_BUT_RUN_JS);
                sections.put("permissions", permissions);
                yield new StartSources.Loaded(origin(preset), sections);
            }
            case "web-open" -> web(preset, sections, sandbox("shared-local", "default"));
            case "web-hardened" -> {
                StartGroup.hardened(sections);
                yield web(preset, sections, sandbox("docker-isolated", "none").put("scope", "chat"));
            }
            default -> throw new IllegalStateException("No content for preset " + preset.id());
        };
    }

    private static StartSources.Loaded web(Preset preset, Map<String, JsonNode> sections, ObjectNode developerSandbox) {
        List<Role> roles = List.of(
                new Role(DEVELOPER, List.of("*"), false, Role.APPROVAL_ASK, false, Map.of(),
                        Map.of(Role.SANDBOX, developerSandbox)),
                new Role(GUEST, List.of("run_js"), false, Role.APPROVAL_ASK, false, Map.of(), Map.of()));
        List<User> users = List.of(
                user(User.ADMIN_ROLE, "Administrator", User.ADMIN_ROLE, "admin123"),
                user(DEVELOPER, "Developer", DEVELOPER, "developer123"),
                user(GUEST, "Guest", GUEST, "guest123"));
        return new StartSources.Loaded(origin(preset), sections, roles, users);
    }

    private static ObjectNode sandbox(String kind, String network) {
        return MAPPER.createObjectNode().put("kind", kind).put("network", network);
    }

    private static User user(String id, String name, String role, String password) {
        return new User(id, name, role, Map.of(), PasswordHasher.hash(password), null, null, null, null, null, null,
                null, null);
    }

    private static String origin(Preset preset) {
        return "preset:" + preset.id();
    }
}
