package org.kendar.llm.js;

import org.kendar.llm.harness.tools.ToolContext;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Picks the engine of one run from the settings ({@code strategy}, {@code roleStrategies}) and the roles of the caller.
 * Fails closed: a strategy that nothing provides, that the administrator blocked ({@code inProcessAllowed=false}), or
 * whose engine cannot be opened, ends the run with an error and never falls back to another strategy.
 */
final class EngineSelector implements AutoCloseable {

    private static final Set<String> IN_PROCESS_IDS = Set.of(JsSettings.IN_PROCESS, "isolated", "constrained");

    private final JsSettings settings;
    private final ScriptEngine inProcess;
    private final String inProcessReason;
    private final ScriptEngines registry;
    private final Function<ToolContext, Set<String>> roles;
    private final Map<String, ScriptEngine> opened = new ConcurrentHashMap<>();

    /**
     * @param inProcess       the engine of the {@code engine} setting, already open; null when there is none
     * @param inProcessReason why there is none (reported to a run that selects an in-process strategy)
     * @param roles           the roles of the user behind a call; empty where there are no users (the command line)
     */
    EngineSelector(JsSettings settings, ScriptEngine inProcess, String inProcessReason, ScriptEngines registry,
                   Function<ToolContext, Set<String>> roles) {
        this.settings = settings;
        this.inProcess = inProcess;
        this.inProcessReason = inProcessReason;
        this.registry = registry;
        this.roles = roles;
    }

    /** The strategy id a run of a user with these roles uses. */
    String strategyFor(Set<String> roles) {
        Set<String> picked = new HashSet<>();
        for (String role : roles) {
            String s = settings.roleStrategies().get(role);
            if (s != null) picked.add(s);
        }
        if (picked.isEmpty()) return settings.strategy();
        // a contributed strategy beats every in-process one (in-process, isolated, constrained)
        if (picked.stream().anyMatch(s -> !IN_PROCESS_IDS.contains(s))) picked.removeAll(IN_PROCESS_IDS);
        if (picked.size() > 1) picked.remove(JsSettings.IN_PROCESS);
        return picked.stream().sorted().findFirst().orElse(settings.strategy());
    }

    ScriptEngine engineFor(ToolContext ctx) {
        Set<String> r = roles.apply(ctx);
        return engine(strategyFor(r == null ? Set.of() : r));
    }

    /** @throws ScriptEngineUnavailableException when the strategy cannot run */
    ScriptEngine engine(String strategy) {
        if (IN_PROCESS_IDS.contains(strategy)) return inProcessEngine(strategy);
        ScriptEngine e = opened.get(strategy);
        if (e != null) return e;
        ScriptEngineProvider p = registry.find(strategy).orElseThrow(() -> new ScriptEngineUnavailableException(
                "run_js is disabled for this role: it selects the '" + strategy + "' script strategy and no installed "
                        + "plugin provides it. Install the plugin that provides it or change the js plugin settings "
                        + "(strategy / roleStrategies). run_js does not fall back to another strategy."));
        try {
            ScriptEngine fresh = p.open(settings);
            ScriptEngine prev = opened.putIfAbsent(strategy, fresh);
            if (prev != null) {
                fresh.close();
                return prev;
            }
            return fresh;
        } catch (ScriptEngineUnavailableException ex) {
            throw ex;
        } catch (RuntimeException | LinkageError ex) { // boundary: a provider that cannot open fails the run, closed
            throw new ScriptEngineUnavailableException("run_js is disabled for this role: the '" + strategy
                    + "' script engine could not be opened: " + ex, ex);
        }
    }

    private ScriptEngine inProcessEngine(String strategy) {
        if (!settings.inProcessAllowed()) {
            throw new ScriptEngineUnavailableException("run_js is disabled for this role: it selects the '" + strategy
                    + "' script strategy, which the administrator blocked (js plugin setting inProcessAllowed=false). "
                    + "Select a contributed strategy such as 'container'. run_js does not fall back to another strategy.");
        }
        if (inProcess != null && (strategy.equals(JsSettings.IN_PROCESS) || strategy.equals(inProcess.strategy()))) {
            return inProcess;
        }
        if (inProcess == null && strategy.equals(JsSettings.IN_PROCESS)) {
            throw new ScriptEngineUnavailableException("run_js is disabled for this role: it selects the in-process "
                    + "script strategy and there is no in-process engine: " + inProcessReason
                    + ". run_js does not fall back to another strategy.");
        }
        return opened.computeIfAbsent(strategy, this::openInProcess);
    }

    private ScriptEngine openInProcess(String strategy) {
        try {
            return InProcess.open(settings.withEngine("isolated".equals(strategy)
                    ? JsSettings.EngineChoice.ISOLATED : JsSettings.EngineChoice.CONSTRAINED));
        } catch (RuntimeException | LinkageError ex) { // boundary: fail closed
            throw new ScriptEngineUnavailableException("run_js is disabled for this role: the '" + strategy
                    + "' script engine is not available: " + ex.getMessage(), ex);
        }
    }

    @Override
    public void close() {
        opened.values().forEach(ScriptEngine::close);
        opened.clear();
    }
}
