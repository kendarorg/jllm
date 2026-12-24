package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Every plugin the harness and the {@link WebPluginHost} found, loaded or not, published in the {@link ServiceRegistry}.
 * A harness plugin and a web plugin with one id are the two halves of one plugin: their declarations are joined.
 */
public final class PluginCatalog {

    /**
     * @param source     {@code classpath}, a jar path, or {@code code} for a plugin the application passes itself
     * @param descriptor what the plugin declares
     * @param loaded     installed in this process
     */
    public record Entry(String id, String source, PluginDescriptor descriptor, boolean loaded) {
        /** Passed by the application: it runs unless its entry says {@code enabled: false}. */
        public boolean code() {
            return "code".equals(source);
        }
    }

    private static final class Found {
        final List<JllmPlugin> halves = new ArrayList<>();
        String source;
        PluginDescriptor descriptor;
        boolean loaded;
    }

    private final Map<String, Found> plugins = new LinkedHashMap<>();
    /** Where the switch of the host is; null: none. */
    private ServiceRegistry services;

    /** The catalog of the registry, published when it is not there yet. */
    public static PluginCatalog of(ServiceRegistry services) {
        synchronized (services) {
            var there = services.lookup(PluginCatalog.class);
            if (there.isPresent()) return there.get();
            PluginCatalog fresh = new PluginCatalog();
            fresh.services = services;
            services.publish(PluginCatalog.class, fresh);
            return fresh;
        }
    }

    /** @throws IllegalStateException when the plugin does not describe itself, naming it */
    public synchronized void add(JllmPlugin plugin, String source) {
        PluginDescriptor d;
        try {
            d = plugin.describe();
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Plugin '" + plugin.id() + "' has an invalid description: " + e.getMessage(), e);
        } catch (AbstractMethodError e) { // a jar compiled before describe() existed
            throw new IllegalStateException("Plugin '" + plugin.id() + "' (" + source + ") was built for another version of "
                    + "jllm: it has no describe(). Build it again, or list its jar in .jarignore", e);
        }
        if (d == null) throw new IllegalStateException("Plugin '" + plugin.id() + "' does not describe itself");
        Found f = plugins.computeIfAbsent(plugin.id(), k -> new Found());
        f.halves.add(plugin);
        if (f.source == null) f.source = source;
        f.descriptor = f.descriptor == null ? d : join(f.descriptor, d);
    }

    private static PluginDescriptor join(PluginDescriptor a, PluginDescriptor b) {
        List<SettingField> settings = new ArrayList<>(a.settings());
        b.settings().stream().filter(f -> settings.stream().noneMatch(o -> o.key().equals(f.key()))).forEach(settings::add);
        List<UserConnection> connections = new ArrayList<>(a.connections());
        b.connections().stream().filter(c -> connections.stream().noneMatch(o -> o.name().equals(c.name())))
                .forEach(connections::add);
        return new PluginDescriptor(a.description(), settings, connections, a.ui() != null ? a.ui() : b.ui());
    }

    public synchronized void loaded(String id) {
        Found f = plugins.get(id);
        if (f != null) f.loaded = true;
    }

    /** Loaded, and not switched off since ({@link PluginSwitch}). */
    public boolean running(String id) {
        return find(id).map(Entry::loaded).orElse(false) && (services == null || PluginSwitch.isOn(services, id));
    }

    /** Every plugin, by id. */
    public synchronized List<Entry> all() {
        return plugins.entrySet().stream().map(e -> entry(e.getKey(), e.getValue()))
                .sorted(java.util.Comparator.comparing(Entry::id)).toList();
    }

    public synchronized Optional<Entry> find(String id) {
        return Optional.ofNullable(plugins.get(id)).map(f -> entry(id, f));
    }

    private static Entry entry(String id, Found f) {
        return new Entry(id, f.source, f.descriptor, f.loaded);
    }

    /**
     * Asks the plugin to check merged values.
     *
     * @throws IllegalArgumentException with the message to show
     */
    public void validate(String id, JsonNode merged) {
        List<JllmPlugin> halves;
        synchronized (this) {
            Found f = plugins.get(id);
            if (f == null) throw new IllegalArgumentException("Unknown plugin " + id);
            halves = List.copyOf(f.halves);
        }
        halves.forEach(p -> p.validateSettings(merged));
    }

    /**
     * A file of the page of a running plugin; empty for a plugin that is not loaded, is switched off or has no page, and for a path that is
     * not a file below the declared folder of the plugin's own jar.
     *
     * @param path relative to the folder
     */
    public Optional<byte[]> page(String id, String path) throws IOException {
        if (!running(id)) return Optional.empty();
        List<JllmPlugin> halves;
        UiEntry ui;
        synchronized (this) {
            Found f = plugins.get(id);
            if (f == null || !f.loaded || f.descriptor.ui() == null) return Optional.empty();
            ui = f.descriptor.ui();
            halves = List.copyOf(f.halves);
        }
        if (!UiEntry.relative(path)) return Optional.empty();
        for (JllmPlugin p : halves) {
            ClassLoader loader = p.getClass().getClassLoader();
            // only the plugin's own jar: getResource would look in the host first
            URL url = loader instanceof URLClassLoader u
                    ? u.findResource(ui.root() + path) : loader.getResource(ui.root() + path);
            if (url == null || directory(url)) continue;
            URLConnection c = url.openConnection();
            c.setUseCaches(false);
            try (InputStream in = c.getInputStream()) {
                return Optional.of(in.readAllBytes());
            }
        }
        return Optional.empty();
    }

    private static boolean directory(URL url) throws IOException {
        if ("file".equals(url.getProtocol())) {
            try {
                return !Files.isRegularFile(Path.of(url.toURI()));
            } catch (java.net.URISyntaxException e) {
                return true;
            }
        }
        if (url.openConnection() instanceof JarURLConnection jar) {
            jar.setUseCaches(false);
            try (var file = jar.getJarFile()) {
                return jar.getJarEntry() == null || jar.getJarEntry().isDirectory();
            }
        }
        return false;
    }
}
