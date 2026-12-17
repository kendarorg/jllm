package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Group 7 review: what apply would change against the current target, and the settings that are weaker than the
 * chosen security level. Every weaker setting needs an explicit confirm before apply.
 */
public final class Review {

    public record Warning(String id, String message) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> WEAK_KINDS = Set.of("none", "shared-local", "docker-open");

    private Review() {
    }

    public static ObjectNode build(DraftService drafts) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        ObjectNode out = MAPPER.createObjectNode();
        ObjectNode targetNode = out.putObject("target");
        targetNode.put("kind", target.sql() ? "sql" : "files");
        targetNode.put("description", target.describe());

        Map<String, JsonNode> sections = drafts.sections();
        Map<String, JsonNode> roles = draftRoles(drafts, target);
        Map<String, JsonNode> users = target.web() ? files(drafts.usersDir()) : Map.of();

        out.put("diffAvailable", !target.sql());
        if (target.sql()) {
            out.putNull("sections");
            out.putNull("roles");
            out.putNull("users");
        } else {
            out.set("sections", diff(currentSections(target), sections));
            out.set("roles", diff(files(target.root().resolve(Target.PERMISSIONS)), roles));
            out.set("users", diff(files(target.root().resolve(Target.USERS)), users));
        }
        ArrayNode warnings = out.putArray("warnings");
        warnings(choices.level(), sections, roles).forEach(w -> warnings.addObject()
                .put("id", w.id())
                .put("message", w.message()));
        return out;
    }

    public static List<Warning> warnings(DraftService drafts) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        return warnings(choices.level(), drafts.sections(), draftRoles(drafts, target));
    }

    private static Map<String, JsonNode> draftRoles(DraftService drafts, Target target) {
        return target.web() ? files(drafts.permissionsDir()) : Map.of();
    }

    static List<Warning> warnings(String level, Map<String, JsonNode> sections, Map<String, JsonNode> roles) {
        JsonNode tree = MAPPER.valueToTree(sections);
        List<Warning> out = new ArrayList<>();
        String effective = level == null ? "standard" : level;
        if (!"hardened".equals(effective)) {
            out.add(new Warning("level", "Security level '" + effective
                    + "' is not hardened: these settings are for testing. Confirm to accept them."));
        }
        if (tree.at("/sandbox/docker/allowInsecure").asBoolean(false)) {
            out.add(new Warning("allow-insecure", "sandbox.docker.allowInsecure is on: the Docker daemon may be reached over plain HTTP."));
        }
        if ("hardened".equals(effective)) {
            String profile = tree.at("/sandbox/docker/profile").asText("standard");
            if (!"hardened".equalsIgnoreCase(profile)) {
                out.add(new Warning("docker-profile", "sandbox.docker.profile is '" + profile + "', weaker than hardened."));
            }
        }
        roles.forEach((name, role) -> {
            if ("hardened".equals(effective)) {
                String kind = role.at("/sandbox/kind").asText("none");
                if (WEAK_KINDS.contains(kind)) {
                    out.add(new Warning("role-kind:" + name, "Role '" + name + "' uses sandbox kind '" + kind
                            + "', weaker than hardened."));
                }
            }
            if (role.at("/sandbox/cleanup").isObject()) {
                out.add(new Warning("role-cleanup:" + name, "Role '" + name + "' overrides sandbox cleanup. "
                        + "The wizard sets cleanup globally, so this override is not from the wizard."));
            }
        });
        return out;
    }

    static Map<String, JsonNode> currentSections(Target target) {
        Path file = target.root().resolve(target.settingsName());
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        return new FileSettingsSink(file).sections();
    }

    /** One JSON file per name ({@code <name>.json}), sorted by name. A missing folder reads as empty. */
    static Map<String, JsonNode> files(Path dir) {
        Map<String, JsonNode> out = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> list = Files.list(dir)) {
            list.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().forEach(p -> {
                String name = p.getFileName().toString();
                out.put(name.substring(0, name.length() - ".json".length()), read(p));
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list " + dir, e);
        }
        return out;
    }

    private static JsonNode read(Path file) {
        try {
            return MAPPER.readTree(file.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    static ObjectNode diff(Map<String, JsonNode> before, Map<String, JsonNode> after) {
        ArrayNode added = MAPPER.createArrayNode();
        ArrayNode changed = MAPPER.createArrayNode();
        ArrayNode removed = MAPPER.createArrayNode();
        after.forEach((name, value) -> {
            if (!before.containsKey(name)) {
                added.add(name);
            } else if (!before.get(name).equals(value)) {
                changed.add(name);
            }
        });
        before.keySet().stream().filter(name -> !after.containsKey(name)).forEach(removed::add);
        ObjectNode out = MAPPER.createObjectNode();
        out.set("added", added);
        out.set("changed", changed);
        out.set("removed", removed);
        return out;
    }
}
