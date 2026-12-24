package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.UserConnection;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Group 2: the plugin folder (a wizard choice), the plugins enabled from it with their global settings ({@code plugins}
 * section) and the global skills ({@code skills} section). Only plugins already in the folder can be listed; nothing is
 * downloaded.
 */
public final class PluginGroup {

    public ObjectNode get(DraftService drafts) {
        WizardChoices choices = drafts.choices().orElse(WizardChoices.NONE);
        Map<String, JsonNode> sections = drafts.sections();
        ObjectNode out = Fields.MAPPER.createObjectNode();
        out.put("pluginDir", choices.pluginDir());
        out.put("web", !IntegrationGroup.cliInterface(drafts));
        out.put("publicUrl", drafts.publicUrl());
        out.put("publicUrlOfSignIn", drafts.signInPublicUrl() != null);
        out.set("plugins", Secrets.masked(stored(sections)));
        JsonNode skills = sections.get("skills");
        out.set("skills", skills != null && skills.isArray() ? skills : Fields.MAPPER.createArrayNode());
        return out;
    }

    /**
     * Saves the group. {@code plugins} names only what changes: a plugin or a key that is not given keeps what the draft
     * holds, and a null value resets its key. The same for {@code publicUrl}.
     */
    public void put(DraftService drafts, JsonNode body) {
        ObjectNode in = Fields.object(body, "The plugin settings");
        String pluginDir = pluginDir(Fields.text(in, "pluginDir"));
        boolean web = !IntegrationGroup.cliInterface(drafts);
        ArrayNode skills = skills(in.get("skills"), web);
        String publicUrl = Fields.text(in, "publicUrl");
        if (publicUrl != null) {
            Fields.httpUrl("Public URL", publicUrl);
        }
        Map<String, JsonNode> sections = new LinkedHashMap<>(drafts.sections());
        ObjectNode before = stored(sections);
        String effectiveUrl = drafts.signInPublicUrl() != null || !in.has("publicUrl") ? drafts.publicUrl() : publicUrl;
        ObjectNode plugins = plugins(in.get("plugins"), before, pluginDir, web, effectiveUrl);

        replaceOrRemove(sections, "plugins", plugins);
        replaceOrRemove(sections, "skills", skills);
        drafts.save(sections);
        drafts.saveChoices(drafts.choices().orElse(WizardChoices.NONE).withPluginDir(pluginDir));
        if (in.has("publicUrl") && drafts.signInPublicUrl() == null) {
            drafts.savePublicUrl(publicUrl);
        }
    }

    /** Lists the plugins a folder holds, with what each declares. Runs plugin code: only for a folder the user chose. */
    public ObjectNode scan(String directory) {
        if (directory == null || directory.isBlank()) {
            throw SetupException.badRequest("Choose the plugin folder first");
        }
        PluginFolder folder = PluginFolder.read(Path.of(directory.strip()));
        ObjectNode out = Fields.MAPPER.createObjectNode();
        ArrayNode plugins = out.putArray("plugins");
        folder.jars().forEach((id, jar) -> {
            ObjectNode plugin = plugins.addObject().put("id", id).put("jar", jar);
            folder.find(id).ifPresent(d -> describe(plugin, d));
        });
        out.set("warnings", Fields.MAPPER.valueToTree(folder.warnings()));
        return out;
    }

    private static void describe(ObjectNode out, PluginDescriptor descriptor) {
        out.put("description", descriptor.description());
        ArrayNode fields = out.putArray("fields");
        for (SettingField f : descriptor.fields()) {
            ObjectNode field = fields.addObject()
                    .put("key", f.key()).put("type", f.type().name()).put("label", f.label()).put("help", f.help());
            field.set("default", f.defaultValue());
            field.set("options", Fields.MAPPER.valueToTree(f.options()));
            field.put("min", f.min()).put("max", f.max());
            field.set("levels", Fields.MAPPER.valueToTree(f.levels().stream().sorted().toList()));
            field.put("restart", f.restart());
        }
        ArrayNode connections = out.putArray("connections");
        for (UserConnection c : descriptor.connections()) {
            connections.addObject().put("name", c.name()).put("label", c.label()).put("kind", c.kind().name())
                    .put("perUser", c.perUser());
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

    private static ObjectNode stored(Map<String, JsonNode> sections) {
        return sections.get("plugins") instanceof ObjectNode plugins ? plugins : Fields.MAPPER.createObjectNode();
    }

    private static ObjectNode plugins(JsonNode node, ObjectNode stored, String pluginDir, boolean web, String publicUrl) {
        ObjectNode out = stored.deepCopy();
        if (node == null || node.isNull()) {
            return out;
        }
        for (Map.Entry<String, JsonNode> given : Fields.object(node, "The plugins").properties()) {
            String id = given.getKey();
            if (!HarnessPlugin.ID_PATTERN.matcher(id).matches()) {
                throw SetupException.badRequest("Plugin id '" + id + "' is not valid");
            }
            JsonNode before = stored.get(id);
            ObjectNode change = Secrets.restoreMasked(Fields.object(given.getValue(), "Plugin '" + id + "'"), before);
            ObjectNode entry = merged(id, change, before);
            // an entry that does not change is not checked: an imported one must not stop the other edits
            if (!entry.equals(before) && pluginDir != null) {
                check(PluginFolder.read(Path.of(pluginDir)), id, change, entry, before, web, publicUrl);
            }
            out.set(id, entry);
        }
        return out;
    }

    /** The entry of the draft with the given keys changed. */
    private static ObjectNode merged(String id, ObjectNode change, JsonNode before) {
        ObjectNode entry = before instanceof ObjectNode b ? b.deepCopy() : Fields.MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> e : change.properties()) {
            if (!"settings".equals(e.getKey())) {
                entry.set(e.getKey(), e.getValue());
            }
        }
        boolean known = before instanceof ObjectNode && !change.has("enabled");
        if (!known && !entry.path("enabled").isBoolean()) {
            throw SetupException.badRequest("Plugin '" + id + "' needs enabled: true or false");
        }
        JsonNode given = change.get("settings");
        if (given == null || given.isNull()) {
            return entry;
        }
        ObjectNode settings = (ObjectNode) PluginFolder.settings(entry);
        for (Map.Entry<String, JsonNode> e : Fields.object(given, "The settings of plugin '" + id + "'").properties()) {
            JsonNode value = e.getValue();
            if (Secrets.hidden(e.getKey(), value)) {
                throw SetupException.badRequest("Plugin '" + id + "': '" + e.getKey() + "' is hidden (" + Secrets.MASK
                        + ") and was not found in the draft to keep: enter an env:NAME reference");
            }
            boolean nothing = value.isNull() || value.isTextual() && value.asText().isBlank();
            if (nothing && !value.equals(settings.get(e.getKey()))) {
                settings.remove(e.getKey());
            } else {
                settings.set(e.getKey(), value);
            }
        }
        if (settings.isEmpty()) {
            entry.remove("settings");
        } else {
            entry.set("settings", settings);
        }
        return entry;
    }

    /** Refuses an entry the plugin could not run with. A plugin that is not in the folder is not checked. */
    private static void check(PluginFolder folder, String id, ObjectNode change, ObjectNode entry, JsonNode before,
                              boolean web, String publicUrl) {
        PluginDescriptor descriptor = folder.find(id).orElse(null);
        if (descriptor == null) {
            return;
        }
        for (Map.Entry<String, JsonNode> e : PluginFolder.settings(change).properties()) {
            boolean global = descriptor.field(e.getKey())
                    .map(f -> f.levels().contains(SettingField.Level.GLOBAL)).orElse(true);
            if (!global && !e.getValue().isNull()) {
                throw SetupException.badRequest("Plugin '" + id + "': '" + e.getKey() + "' has no value for everybody: "
                        + "it is set per role or by each user in jllm-web");
            }
        }
        JsonNode settings = PluginFolder.settings(entry);
        boolean enabled = entry.path("enabled").asBoolean(false);
        if (!enabled && settings.equals(PluginFolder.settings(before))) {
            return; // switching a plugin off is always possible
        }
        String problem = folder.problem(id, settings);
        if (problem != null) {
            throw SetupException.badRequest(problem);
        }
        if (enabled && web && publicUrl == null && folder.redirects(id, settings)) {
            throw SetupException.badRequest("Plugin '" + id + "' logs every user in through a browser redirect: give the "
                    + "public URL of jllm first");
        }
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
