package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.auth.PluginConnection;
import org.kendar.llm.harness.plugin.JarIgnore;
import org.kendar.llm.harness.plugin.JllmPlugin;
import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginLoader;
import org.kendar.llm.harness.plugin.PluginMerge;
import org.kendar.llm.harness.plugin.PluginServices;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.WebPluginHost;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * What the plugins of one folder say about themselves, harness and web plugins together; none is installed. Reading a
 * folder runs code of its jars, so only a folder the user scanned or saved is read, and only again when its files change.
 */
public final class PluginFolder {

    private static final PluginFolder NONE = new PluginFolder();

    private record Read(String state, PluginFolder folder) {
    }

    private static final Map<Path, Read> READ = new HashMap<>();

    private final PluginCatalog catalog = new PluginCatalog();
    /** Plugin id to jar name. */
    private final Map<String, String> jars = new TreeMap<>();
    private final List<String> warnings = new ArrayList<>();

    private PluginFolder() {
    }

    /** The folder saved in the draft; without plugins when there is none or it is gone. */
    public static PluginFolder of(DraftService drafts) {
        String dir = drafts.choices().map(WizardChoices::pluginDir).orElse(null);
        return dir == null || dir.isBlank() || !Files.isDirectory(Path.of(dir)) ? NONE : read(Path.of(dir));
    }

    static PluginFolder read(Path directory) {
        Path dir = directory.toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw SetupException.badRequest("Plugin folder not found: " + dir);
        }
        try {
            String state = state(dir);
            synchronized (READ) {
                Read last = READ.get(dir);
                if (last == null || !last.state().equals(state)) {
                    PluginFolder folder = new PluginFolder();
                    folder.discover(dir);
                    last = new Read(state, folder);
                    READ.put(dir, last);
                }
                return last.folder();
            }
        } catch (IOException | RuntimeException e) {
            throw SetupException.badRequest("Cannot read the plugins in " + dir + ": " + e.getMessage());
        }
    }

    /** Name, size and time of the files a scan depends on. */
    private static String state(Path dir) throws IOException {
        StringBuilder out = new StringBuilder();
        try (Stream<Path> list = Files.list(dir)) {
            for (Path p : list.sorted().toList()) {
                String name = p.getFileName().toString();
                if (name.endsWith(".jar") || name.equals(JarIgnore.FILE)) {
                    out.append(name).append('|').append(Files.size(p)).append('|')
                            .append(Files.getLastModifiedTime(p)).append('\n');
                }
            }
        }
        return out.toString();
    }

    private void discover(Path dir) {
        try {
            Map<String, String> seen = new HashMap<>();
            PluginLoader.discover(dir, true, warnings).forEach(c -> add(c.plugin(), dir, seen));
        } catch (ServiceConfigurationError | LinkageError e) {
            warnings.add("The harness plugins of this folder cannot be loaded: " + e.getMessage());
        }
        try {
            Map<String, String> seen = new HashMap<>();
            WebPluginHost.discover(dir).forEach(p -> add(p, dir, seen));
        } catch (ServiceConfigurationError | LinkageError e) {
            warnings.add("The web plugins of this folder cannot be loaded: " + e.getMessage());
        }
    }

    /** @param seen the plugins of the same kind so far: one id twice stops jllm at the start */
    private void add(JllmPlugin plugin, Path dir, Map<String, String> seen) {
        String jar = jar(plugin, dir);
        if (jar == null) {
            return; // of the setup's own class path
        }
        try {
            String id = plugin.id();
            if (id == null || !JllmPlugin.ID_PATTERN.matcher(id).matches()) {
                warnings.add("A plugin of " + jar + " has the invalid id '" + id + "'");
                return;
            }
            String other = seen.putIfAbsent(id, jar);
            if (other != null) {
                warnings.add("Two plugins have the id '" + id + "' (" + other + " and " + jar
                        + "): jllm does not start with both in the folder");
                return;
            }
            catalog.add(plugin, jar);
            jars.putIfAbsent(id, jar);
        } catch (RuntimeException | LinkageError e) { // plugin code: the others are still listed
            warnings.add("A plugin of " + jar + " cannot describe itself: " + message(e));
        }
    }

    private static String jar(JllmPlugin plugin, Path dir) {
        CodeSource source = plugin.getClass().getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return null;
        }
        try {
            Path jar = Path.of(source.getLocation().toURI());
            return dir.equals(jar.getParent()) ? jar.getFileName().toString() : null;
        } catch (URISyntaxException | IllegalArgumentException e) {
            return null;
        }
    }

    /** Plugin id to the name of its jar. */
    Map<String, String> jars() {
        return jars;
    }

    List<String> warnings() {
        return warnings;
    }

    Optional<PluginDescriptor> find(String id) {
        return catalog.find(id).map(PluginCatalog.Entry::descriptor);
    }

    /**
     * What is wrong with the global values of a plugin; null when nothing is, or the plugin is not in the folder. A key
     * without a field is left to the plugin.
     */
    public String problem(String id, JsonNode settings) {
        PluginDescriptor descriptor = find(id).orElse(null);
        if (descriptor == null) {
            return null;
        }
        try {
            for (SettingField field : descriptor.fields()) {
                JsonNode value = settings.get(field.key());
                if (value != null && !value.isNull() && field.levels().contains(SettingField.Level.GLOBAL)) {
                    field.check(value);
                }
            }
            catalog.validate(id, PluginMerge.merge(descriptor, settings, List.of()));
            return null;
        } catch (IllegalArgumentException e) {
            return "Plugin '" + id + "': " + message(e);
        } catch (RuntimeException | LinkageError e) { // plugin code
            return "Plugin '" + id + "' cannot check its settings: " + message(e);
        }
    }

    /** The connections that keep a token per user and can work with these settings, as jllm-web selects them. */
    private List<PluginConnection> perUser(String id, JsonNode settings) {
        PluginDescriptor descriptor = find(id).orElse(null);
        if (descriptor == null) {
            return List.of();
        }
        try {
            // whether the secret variable is set is known only where jllm runs
            return PluginServices.configured(id, descriptor, settings, name -> "set", warning -> {
            }).stream().filter(c -> c.connection().perUser()).toList();
        } catch (IllegalArgumentException e) {
            return List.of(); // refused by problem()
        }
    }

    boolean redirects(String id, JsonNode settings) {
        return perUser(id, settings).stream().anyMatch(PluginConnection::needsRedirect);
    }

    /** The enabled plugins that keep a token per user: jllm-web needs its token key for them. */
    public List<String> needingTokenKey(JsonNode plugins) {
        return enabled(plugins).stream().filter(id -> !perUser(id, settings(plugins.get(id))).isEmpty()).toList();
    }

    /** The enabled plugins whose users log in through a browser redirect: jllm-web needs its public URL for them. */
    public List<String> needingPublicUrl(JsonNode plugins) {
        return enabled(plugins).stream().filter(id -> redirects(id, settings(plugins.get(id)))).toList();
    }

    public static List<String> enabled(JsonNode plugins) {
        List<String> out = new ArrayList<>();
        if (plugins != null && plugins.isObject()) {
            plugins.fields().forEachRemaining(e -> {
                if (e.getValue().path("enabled").asBoolean(false)) {
                    out.add(e.getKey());
                }
            });
        }
        return out;
    }

    /** The {@code settings} of an entry of the {@code plugins} section; empty when it has none. */
    public static JsonNode settings(JsonNode entry) {
        JsonNode settings = entry == null ? null : entry.get("settings");
        return settings != null && settings.isObject() ? settings : Fields.MAPPER.createObjectNode();
    }

    private static String message(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
