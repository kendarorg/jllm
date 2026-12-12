package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.sandbox.ContainerExec;
import org.kendar.llm.harness.sandbox.ScriptImage;
import org.kendar.llm.js.ScriptEngines;
import org.slf4j.LoggerFactory;

import java.util.function.Supplier;

/**
 * Adds the {@code container} script strategy to {@code run_js}: scripts run in a Docker container instead of on the web
 * node. Needs {@code jllm-js} installed (provided, never bundled); a role selects it with the js plugin setting
 * {@code roleStrategies} or {@code strategy}. Without Docker, a role that selects it gets an error, not the in-process
 * engine.
 * <p>
 * Setting {@code image} (initial value; a host that publishes a {@link ScriptImage}, the web UI, overrides it while it
 * has one): empty runs the scripts in the chat's sandbox container, a reference runs them in a dedicated container
 * started from that image, which must contain {@code /opt/jllm/jsrunner/jsrun} and {@code jskill}.
 */
public final class DockerJsPlugin implements HarnessPlugin {

    @Override
    public String id() {
        return "dockerjs";
    }

    /** The image in force: the host's value when it has one, else the plugin setting. */
    static Supplier<String> imageOf(ServiceRegistry services, String initial, String invalid) {
        return () -> {
            String host = services.lookup(ScriptImage.class).map(ScriptImage::image).orElse(null);
            if (host != null && !host.isBlank()) return host;
            if (invalid != null) throw new IllegalStateException(invalid);
            return initial;
        };
    }

    /** The setting {@code image}; throws {@link IllegalArgumentException} when it is not an image reference. */
    static String initialImage(JsonNode settings) {
        JsonNode v = settings == null ? null : settings.get("image");
        if (v == null || v.isNull() || (v.isTextual() && v.asText().isBlank())) return null;
        if (!v.isTextual() || !ScriptImage.valid(v.asText().strip())) {
            throw new IllegalArgumentException("Plugin 'dockerjs': 'image' must be an image reference "
                    + "(repo/name:tag or repo/name@sha256:...), or empty");
        }
        return v.asText().strip();
    }

    @Override
    public void install(PluginRegistrar registrar, JsonNode settings) {
        ServiceRegistry services = registrar.services();
        String initial;
        String invalid = null;
        try {
            initial = initialImage(settings);
        } catch (IllegalArgumentException e) { // fail closed: scripts cannot run, they do not use the sandbox container
            initial = null;
            invalid = e.getMessage();
            LoggerFactory.getLogger(DockerJsPlugin.class).error("{}", invalid);
        }
        Supplier<String> image = imageOf(services, initial, invalid);
        try {
            java.util.function.Supplier<java.util.Optional<ContainerExec>> containers = () -> services.lookup(ContainerExec.class);
            ContainerScriptProvider.bind(containers, image);
            if (ScriptEngines.shared().find(ContainerScriptEngine.STRATEGY).isEmpty()) {
                ScriptEngines.shared().register(new ContainerScriptProvider(containers, image));
            }
        } catch (LinkageError e) { // jllm-js is not installed
            LoggerFactory.getLogger(DockerJsPlugin.class).warn(
                    "Plugin 'dockerjs' is disabled: it needs the 'js' plugin (jllm-js) to be installed: {}", e.toString());
        } catch (IllegalStateException e) {
            LoggerFactory.getLogger(DockerJsPlugin.class).warn("Plugin 'dockerjs': {}", e.getMessage());
        }
    }
}
