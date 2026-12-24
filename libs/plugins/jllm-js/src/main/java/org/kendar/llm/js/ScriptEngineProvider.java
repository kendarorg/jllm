package org.kendar.llm.js;

/**
 * Contributes a {@link ScriptEngine} for one strategy id. Register it with {@link ScriptEngines#register} or list the
 * implementation in {@code META-INF/services/org.kendar.llm.js.ScriptEngineProvider} (found by {@link java.util.ServiceLoader}).
 * The ids {@code in-process}, {@code isolated} and {@code constrained} belong to {@code jllm-js}.
 */
public interface ScriptEngineProvider {

    /** Lower case id, {@code [a-z][a-z0-9-]*}, for example {@code container}. */
    String strategy();

    /**
     * Opens the engine; called lazily on first use of the strategy, the result is kept until the selector closes.
     *
     * @param settings the settings at the start, for what the engine is built with; the limits of a run come with
     *                 {@link ScriptRequest#limits()}
     * @throws ScriptEngineUnavailableException when the engine cannot run now (no Docker, no container): the run then
     *                                          fails, it never falls back to another strategy
     */
    ScriptEngine open(JsSettings settings);
}
