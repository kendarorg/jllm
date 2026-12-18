package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginLoader;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Group 2: the plugin folder (a wizard choice), the plugins enabled from it ({@code plugins} section) and the global
 * skills ({@code skills} section). Only plugins already in the folder can be listed; nothing is downloaded.
 */
public final class PluginGroup {

    private static final String CLASSPATH = "classpath";

    public record Installed(String id, String jar) {
    }

    public record Scan(List<Installed> plugins, List<String> warnings) {
    }

    public ObjectNode get(DraftService drafts) {
        WizardChoices choices = drafts.choices().orElse(null);
        Map<String, JsonNode> sections = drafts.sections();
        ObjectNode out = Fields.MAPPER.createObjectNode();
        out.put("pluginDir", choices == null ? null : choices.pluginDir());
        JsonNode plugins = sections.get("plugins");
        out.set("plugins", plugins != null && plugins.isObject() ? plugins : Fields.MAPPER.createObjectNode());
        JsonNode skills = sections.get("skills");
        out.set("skills", skills != null && skills.isArray() ? skills : Fields.MAPPER.createArrayNode());
        return out;
    }

    public void put(DraftService drafts, JsonNode body) {
        ObjectNode in = Fields.object(body, "The plugin settings");
        String pluginDir = pluginDir(Fields.text(in, "pluginDir"));
        ObjectNode plugins = plugins(in.get("plugins"));
        ArrayNode skills = skills(in.get("skills"), !IntegrationGroup.cliInterface(drafts));

        Map<String, JsonNode> sections = new LinkedHashMap<>(drafts.sections());
        replaceOrRemove(sections, "plugins", plugins);
        replaceOrRemove(sections, "skills", skills);
        drafts.save(sections);
        drafts.saveChoices(drafts.choices().orElse(WizardChoices.NONE).withPluginDir(pluginDir));
    }

    /** Lists the plugins a folder holds. Plugin code runs when its class is loaded, so only a folder the user chose is scanned. */
    public Scan scan(String directory) {
        if (directory == null || directory.isBlank()) {
            throw SetupException.badRequest("Choose the plugin folder first");
        }
        Path dir = Path.of(directory.strip()).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw SetupException.badRequest("Plugin folder not found: " + dir);
        }
        List<String> warnings = new ArrayList<>();
        try {
            List<Installed> found = PluginLoader.discover(dir, true, warnings).stream()
                    .filter(candidate -> !CLASSPATH.equals(candidate.source()) && !"code".equals(candidate.source()))
                    .map(candidate -> new Installed(candidate.plugin().id(),
                            Path.of(candidate.source()).getFileName().toString()))
                    .toList();
            return new Scan(found, warnings);
        } catch (RuntimeException e) {
            throw SetupException.badRequest("Cannot read the plugins in " + dir + ": " + e.getMessage());
        }
    }

    private static String pluginDir(String directory) {
        if (directory == null) {
            return null;
        }
        Path dir = Path.of(directory).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw SetupException.badRequest("Plugin folder not found: " + dir);
        }
        return dir.toString();
    }

    private static ObjectNode plugins(JsonNode node) {
        ObjectNode out = Fields.MAPPER.createObjectNode();
        if (node == null || node.isNull()) {
            return out;
        }
        Fields.object(node, "The plugins");
        for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            if (!HarnessPlugin.ID_PATTERN.matcher(entry.getKey()).matches()) {
                throw SetupException.badRequest("Plugin id '" + entry.getKey() + "' is not valid");
            }
            JsonNode enabled = entry.getValue().get("enabled");
            if (enabled == null || !enabled.isBoolean()) {
                throw SetupException.badRequest("Plugin '" + entry.getKey() + "' needs enabled: true or false");
            }
            out.putObject(entry.getKey()).put("enabled", enabled.asBoolean());
        }
        return out;
    }

    /**
     * The global skills: each a markdown file ({@code SKILL.md}). The command line reads the file at run time; the web
     * interface reads no file of the server, so apply copies each file into the web skill store, whose names are
     * {@code a-z, 0-9, _, -}.
     */
    private static ArrayNode skills(JsonNode node, boolean web) {
        ArrayNode out = Fields.MAPPER.createArrayNode();
        for (JsonNode raw : Fields.array(node, "The skills")) {
            ObjectNode skill = Fields.object(raw, "A skill").deepCopy();
            String name = Fields.name("A skill", Fields.text(skill, "name"));
            if (web && !SkillRepository.validName(name)) {
                throw SetupException.badRequest("Skill '" + name + "': the web interface needs a name of 1 to 64 "
                        + "of a-z, 0-9, '_' or '-'");
            }
            String path = Fields.text(skill, "path");
            if (path == null || !Files.isRegularFile(Path.of(path))) {
                throw SetupException.badRequest("Skill '" + name + "': the path is not a file. Give the skill's "
                        + "markdown file, for example /path/to/skill/SKILL.md");
            }
            skill.put("path", Path.of(path).toAbsolutePath().normalize().toString());
            out.add(skill);
        }
        return out;
    }

    private static void replaceOrRemove(Map<String, JsonNode> sections, String key, JsonNode value) {
        if (value.isEmpty()) {
            sections.remove(key);
        } else {
            sections.put(key, value);
        }
    }
}
