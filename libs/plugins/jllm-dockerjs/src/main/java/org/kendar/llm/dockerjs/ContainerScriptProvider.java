package org.kendar.llm.dockerjs;

import org.kendar.llm.harness.sandbox.ContainerExec;
import org.kendar.llm.js.JsSettings;
import org.kendar.llm.js.ScriptEngine;
import org.kendar.llm.js.ScriptEngineProvider;
import org.kendar.llm.js.ScriptEngineUnavailableException;

import java.util.Optional;
import java.util.function.Supplier;

/** Contributes the {@code container} strategy to {@code jllm-js}. */
public final class ContainerScriptProvider implements ScriptEngineProvider {

    /** Where the no-argument instance (found by ServiceLoader, whatever the plugin order) finds the host's containers. */
    private static volatile Supplier<Optional<ContainerExec>> shared = Optional::empty;
    private static volatile Supplier<String> sharedImage = () -> null;

    private final Supplier<Optional<ContainerExec>> containers;
    private final Supplier<String> image;

    /** For ServiceLoader: so the strategy is known to {@code jllm-js} whether or not this plugin installed first. */
    public ContainerScriptProvider() {
        this(() -> shared.get(), () -> sharedImage.get());
    }

    static void bind(Supplier<Optional<ContainerExec>> containers, Supplier<String> image) {
        shared = containers;
        sharedImage = image;
    }

    /**
     * @param containers the host's container access, looked up at each use (the sandbox is built after the plugins)
     * @param image      the dedicated image of the scripts, read at each use; null or blank: the chat's container. May
     *                   throw {@link IllegalArgumentException} for an invalid setting: the scripts then fail
     */
    public ContainerScriptProvider(Supplier<Optional<ContainerExec>> containers, Supplier<String> image) {
        this.containers = containers;
        this.image = image;
    }

    @Override
    public String strategy() {
        return ContainerScriptEngine.STRATEGY;
    }

    @Override
    public ScriptEngine open(JsSettings settings) {
        if (containers.get().isEmpty()) {
            throw new ScriptEngineUnavailableException("run_js is disabled for this role: it selects the 'container' "
                    + "script strategy and this host has no Docker sandbox. run_js does not fall back to the "
                    + "in-process engine.");
        }
        return new ContainerScriptEngine(settings, Tuning.defaults(), new DockerRunnerLauncher(containers, image));
    }
}
