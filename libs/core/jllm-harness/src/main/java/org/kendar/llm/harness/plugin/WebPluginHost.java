package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Loads web plugins and mounts their neutral handlers. Knows no web framework: a controller turns an HTTP call into a
 * {@link WebRequest} and calls {@link #dispatch}. A plugin can only ever be reached under its own id.
 * <p>
 * The events a plugin pushes ({@link PluginEvents}) reach the user's listeners on every node when the host published a
 * shared {@link org.kendar.llm.cluster.Cluster} in the {@link ServiceRegistry}: they travel as cluster signals
 * (topic {@value #EVENT_SIGNAL}). While the cluster backend is down they reach this node's listeners only.
 */
public final class WebPluginHost {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(WebPluginHost.class);
    private record Route(String method, String[] segments, WebHandler handler) {
    }

    private final ServiceRegistry services;
    private final PluginStorages storages;
    private final JsonNode pluginsSettings;
    private final Map<String, WebPlugin> loaded = new LinkedHashMap<>();
    private final Map<String, List<Route>> routes = new ConcurrentHashMap<>();
    private final Map<String, Hub> hubs = new ConcurrentHashMap<>();
    private final List<String> warnings = new ArrayList<>();
    /** Topic of the plugin events shared over the cluster. */
    static final String EVENT_SIGNAL = "plugin.event";
    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();
    /** The shared cluster the plugin events travel on; null on a single node. */
    private final org.kendar.llm.cluster.Cluster cluster;
    private final org.kendar.llm.cluster.Subscription clusterEvents;

    /** @param pluginsSettings the {@code plugins} object: {@code <id>: {enabled, settings}}; may be null */
    public WebPluginHost(ServiceRegistry services, PluginStorages storages, JsonNode pluginsSettings) {
        this.services = services;
        this.storages = storages;
        this.pluginsSettings = pluginsSettings == null ? JsonNodeFactory.instance.objectNode() : pluginsSettings;
        this.cluster = services.lookup(org.kendar.llm.cluster.Cluster.class)
                .filter(org.kendar.llm.cluster.Cluster::shared).orElse(null);
        this.clusterEvents = cluster == null ? null : cluster.signals().subscribe(EVENT_SIGNAL, this::fromCluster);
    }

    /** A plugin event pushed on some node: delivered to this node's listeners of the user. */
    private void fromCluster(org.kendar.llm.cluster.ClusterSignals.Signal s) {
        try {
            JsonNode n = MAPPER.readTree(s.payload());
            Hub hub = hubs.get(n.path("plugin").asText());
            if (hub != null) hub.deliver(n.path("user").asText(), n.path("type").asText(), n.get("data"));
        } catch (IOException e) {
            log.warn("Plugin event from node {} not readable: {}", s.origin(), e.getMessage());
        }
    }

    /** Web plugins on the classpath and in the jars of {@code dir} (may be null). */
    public static List<WebPlugin> discover(Path dir) {
        List<WebPlugin> out = new ArrayList<>();
        for (WebPlugin p : ServiceLoader.load(WebPlugin.class)) out.add(p);
        if (dir == null || !Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.list(dir)) {
            var ignore = JarIgnore.read(dir);
            for (Path jar : s.filter(f -> f.getFileName().toString().endsWith(".jar")).sorted().toList()) {
                if (JarIgnore.ignored(ignore, jar)) { // before any class loader: none of its code runs
                    log.info("plugin jar {} ignored by .jarignore", jar.getFileName());
                    continue;
                }
                URLClassLoader loader = new URLClassLoader(new URL[]{jar.toUri().toURL()},
                        WebPluginHost.class.getClassLoader()); // kept open for the life of the process
                for (var provider : ServiceLoader.load(WebPlugin.class, loader).stream().toList()) {
                    if (provider.type().getClassLoader() == loader) out.add(provider.get());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    public List<String> warnings() {
        return List.copyOf(warnings);
    }

    public List<String> loaded() {
        return List.copyOf(loaded.keySet());
    }

    /**
     * Installs the plugins that are listed and enabled and whose required plugins are loaded.
     * Anything else is skipped with a warning.
     */
    public synchronized void load(List<WebPlugin> candidates) {
        Map<String, WebPlugin> byId = new LinkedHashMap<>();
        for (WebPlugin p : candidates) {
            String id = p.id();
            if (id == null || !HarnessPlugin.ID_PATTERN.matcher(id).matches()) {
                throw new IllegalStateException("Web plugin " + p.getClass().getName() + " has the invalid id " + id);
            }
            if (byId.put(id, p) != null) throw new IllegalStateException("Two web plugins have the id " + id);
            PluginCatalog.of(services).add(p, sourceOf(p));
        }
        List<String> pending = new ArrayList<>();
        for (var e : byId.entrySet()) {
            JsonNode entry = pluginsSettings.get(e.getKey());
            if (entry == null) {
                warnings.add("web plugin " + e.getKey() + " found but not listed under plugins; not loaded");
            } else if (!entry.path("enabled").asBoolean(false)) {
                warnings.add("web plugin " + e.getKey() + " is disabled");
            } else pending.add(e.getKey());
        }
        boolean progress = true;
        while (progress && !pending.isEmpty()) { // dependencies first
            progress = false;
            for (String id : List.copyOf(pending)) {
                WebPlugin p = byId.get(id);
                if (loaded.keySet().containsAll(p.requires())) {
                    try {
                        install(p);
                    } catch (RuntimeException e) { // boundary: a plugin that cannot start is skipped, the application still runs
                        log.warn("Web plugin {} could not start", id, e);
                        routes.remove(id);
                        hubs.remove(id);
                        warnings.add("web plugin " + id + " skipped: " + e.getMessage());
                    }
                    pending.remove(id);
                    progress = true;
                }
            }
        }
        for (String id : pending) {
            warnings.add("web plugin " + id + " skipped: it needs " + byId.get(id).requires()
                    + " which is missing or disabled");
        }
    }

    private static String sourceOf(WebPlugin p) {
        return p.getClass().getClassLoader() instanceof URLClassLoader u && u != WebPluginHost.class.getClassLoader()
                && u.getURLs().length == 1 ? u.getURLs()[0].getPath() : "classpath";
    }

    private void install(WebPlugin p) {
        String id = p.id();
        List<Route> mine = new CopyOnWriteArrayList<>();
        Hub hub = new Hub(id);
        JsonNode entry = pluginsSettings.path(id).path("settings");
        JsonNode settings = entry.isObject() ? entry : JsonNodeFactory.instance.objectNode();
        PluginDescriptor descriptor = p.describe();
        PluginServices own = new PluginServices(id, descriptor, settings, services);
        services.lookup(org.kendar.llm.harness.auth.OAuthSources.class).ifPresent(o -> o.addPlugins(
                PluginServices.configured(id, descriptor, settings, System::getenv, warnings::add)));
        WebContext ctx = new WebContext() {
            @Override
            public JsonNode settings() {
                return settings;
            }

            @Override
            public PluginSettings pluginSettings() {
                return own;
            }

            @Override
            public PluginConnections connections() {
                return own;
            }

            @Override
            public PluginStorage storage() {
                return storages.forPlugin(id);
            }

            @Override
            public PluginEvents events() {
                return hub;
            }

            @Override
            public ServiceRegistry services() {
                return services;
            }

            @Override
            public WebContext route(String method, String pattern, WebHandler handler) {
                mine.add(new Route(method.toUpperCase(), split(pattern), handler));
                return this;
            }
        };
        p.install(ctx);
        routes.put(id, mine);
        hubs.put(id, hub);
        loaded.put(id, p);
        PluginCatalog.of(services).loaded(id);
    }

    /** Unloads every plugin; their routes disappear. */
    public synchronized void close() {
        for (WebPlugin p : loaded.values()) {
            try {
                p.close();
            } catch (RuntimeException e) { // boundary: plugin isolation: a plugin failing to close must not stop the others
                log.warn("Web plugin {} failed to close", p.id(), e);
                warnings.add("web plugin " + p.id() + " failed to close: " + e.getMessage());
            }
        }
        loaded.clear();
        routes.clear();
        hubs.clear();
        if (clusterEvents != null) clusterEvents.close();
    }

    public boolean has(String pluginId) {
        return routes.containsKey(pluginId) && PluginSwitch.isOn(services, pluginId);
    }

    /** The plugin's event channel; null when the plugin is not loaded or switched off. */
    public PluginEvents events(String pluginId) {
        return has(pluginId) ? hubs.get(pluginId) : null;
    }

    public WebResponse dispatch(String pluginId, WebRequest req) {
        List<Route> rs = routes.get(pluginId);
        if (rs == null) return WebResponse.error(404, "No such plugin");
        if (!PluginSwitch.isOn(services, pluginId)) return WebResponse.error(404, PluginSwitch.refusal(pluginId));
        String[] path = split(req.path());
        boolean pathKnown = false;
        for (Route r : rs) {
            Map<String, String> params = match(r.segments(), path);
            if (params == null) continue;
            pathKnown = true;
            if (!r.method().equals(req.method().toUpperCase())) continue;
            try {
                return r.handler().handle(req.withPathParams(params));
            } catch (org.kendar.llm.harness.auth.LoginRequiredException e) { // the user connects, then tries again
                WebResponse refused = WebResponse.error(409, e.getMessage());
                if (refused.body() instanceof com.fasterxml.jackson.databind.node.ObjectNode o) o.put("loginRequired", e.source());
                return refused;
            } catch (Exception e) { // boundary: plugin isolation: a handler failure is a 500
                log.warn("Web plugin {} handler failed", pluginId, e);
                return WebResponse.error(500, String.valueOf(e.getMessage()));
            }
        }
        return pathKnown ? WebResponse.error(405, "Method not allowed") : WebResponse.error(404, "Not found");
    }

    private static String[] split(String p) {
        return Stream.of(p.split("/")).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    private static Map<String, String> match(String[] pattern, String[] path) {
        if (pattern.length != path.length) return null;
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < pattern.length; i++) {
            if (pattern[i].startsWith("{") && pattern[i].endsWith("}")) {
                m.put(pattern[i].substring(1, pattern[i].length() - 1), path[i]);
            } else if (!pattern[i].equals(path[i])) return null;
        }
        return m;
    }

    private final class Hub implements PluginEvents {
        private final String pluginId;
        private final Map<String, List<Consumer<Event>>> listeners = new ConcurrentHashMap<>();

        Hub(String pluginId) {
            this.pluginId = pluginId;
        }

        /** On a shared cluster the event goes to every node (this one included); otherwise to this node's listeners. */
        @Override
        public void push(String user, String type, JsonNode data) {
            if (cluster != null) {
                var n = MAPPER.createObjectNode().put("plugin", pluginId).put("user", user).put("type", type);
                n.set("data", data);
                try {
                    cluster.signals().publish(EVENT_SIGNAL, n.toString());
                    return;
                } catch (org.kendar.llm.cluster.ClusterUnavailableException e) { // boundary: this node's listeners still get it
                    log.debug("Plugin event of {} for this node only: {}", pluginId, e.getMessage());
                }
            }
            deliver(user, type, data);
        }

        void deliver(String user, String type, JsonNode data) {
            for (var l : listeners.getOrDefault(user, List.of())) {
                try {
                    l.accept(new Event(type, data));
                } catch (RuntimeException ignored) { // boundary: listener isolation: a dead listener must not stop the others
                    // a dead listener must not stop the others
                    log.debug("Plugin event listener failed: {}", ignored.toString());
                }
            }
        }

        @Override
        public Runnable subscribe(String user, Consumer<Event> listener) {
            listeners.computeIfAbsent(user, u -> new CopyOnWriteArrayList<>()).add(listener);
            return () -> listeners.getOrDefault(user, new CopyOnWriteArrayList<>()).remove(listener);
        }
    }
}
