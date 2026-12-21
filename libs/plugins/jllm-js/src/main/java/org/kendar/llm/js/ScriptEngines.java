package org.kendar.llm.js;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry of the engines other plugins contribute. Providers arrive by {@link #register} or, on a lookup that finds
 * none, by {@link ServiceLoader} (the class loader of this class and the thread's context class loader). Lookup is lazy
 * (at run time), so plugin load order does not matter.
 */
public final class ScriptEngines {

    /** Ids {@code jllm-js} serves itself; a provider cannot take them. */
    static final Set<String> RESERVED = Set.of(JsSettings.IN_PROCESS, "isolated", "constrained");

    private static final ScriptEngines SHARED = new ScriptEngines();

    private final Map<String, ScriptEngineProvider> providers = new ConcurrentHashMap<>();

    /** The registry of the process; what the plugin uses. Tests make their own with {@code new}. */
    public static ScriptEngines shared() {
        return SHARED;
    }

    public ScriptEngines() {
    }

    /** @throws IllegalArgumentException for a reserved or malformed id; @throws IllegalStateException for a duplicate */
    public void register(ScriptEngineProvider provider) {
        String id = provider.strategy();
        if (id == null || !id.matches("[a-z][a-z0-9-]*")) {
            throw new IllegalArgumentException("Invalid script strategy id: " + id);
        }
        if (RESERVED.contains(id)) throw new IllegalArgumentException("Script strategy id '" + id + "' is reserved");
        if (providers.putIfAbsent(id, provider) != null) {
            throw new IllegalStateException("A script engine for strategy '" + id + "' is already registered");
        }
    }

    public void unregister(String strategy) {
        providers.remove(strategy);
    }

    /** The provider of {@code strategy}: registered, else discovered through {@link ServiceLoader}. */
    public Optional<ScriptEngineProvider> find(String strategy) {
        ScriptEngineProvider p = providers.get(strategy);
        if (p == null) {
            discover();
            p = providers.get(strategy);
        }
        return Optional.ofNullable(p);
    }

    /** Ids of the registered and discovered providers, sorted. */
    public Collection<String> strategies() {
        discover();
        return new TreeMap<>(providers).keySet();
    }

    private void discover() {
        for (ClassLoader cl : new ClassLoader[]{ScriptEngines.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()}) {
            if (cl == null) continue;
            try {
                for (ScriptEngineProvider p : ServiceLoader.load(ScriptEngineProvider.class, cl)) {
                    providers.putIfAbsent(p.strategy(), p);
                }
            } catch (java.util.ServiceConfigurationError e) { // boundary: a broken provider must not break the others
                JsLog.LOG.warn("A script engine provider could not be loaded: {}", e.toString());
            }
        }
    }
}
