package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginSettings;
import org.kendar.llm.harness.plugin.PluginSwitch;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.sandbox.ContainerExec;
import org.kendar.llm.harness.sandbox.ScriptImage;
import org.kendar.llm.js.ScriptEngines;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Supplier;

/**
 * Adds the {@code container} script strategy to {@code run_js}: scripts run in a Docker container instead of on the web
 * node. Needs {@code jllm-js} installed (provided, never bundled); the js plugin setting {@code strategy} selects
 * it, for everybody or for a role. Without Docker a run that selects it gets an error, not the in-process engine.
 * <p>
 * Setting {@code image}, read at each script (a host that publishes a {@link ScriptImage}, the web UI, overrides it
 * while it has one): empty runs the scripts in the chat's sandbox container, a reference runs them in a dedicated container
 * started from that image, which must contain {@code /opt/jllm/jsrunner/jsrun} and {@code jskill}.
 */
public final class DockerJsPlugin implements HarnessPlugin {

    @Override
    public String id() {
        return "dockerjs";
    }

    @Override
    public PluginDescriptor describe() {
        return new PluginDescriptor("Runs the scripts of run_js in a Docker container: the container strategy of the js "
                + "plugin. It needs the js plugin and the Docker sandbox.",
                List.of(SettingField.of("image", SettingField.Type.STRING, "Script image")
                        .withHelp("Empty: the sandbox container of the chat. Else a dedicated container of this image "
                                + "(repo/name:tag or repo/name@sha256:...). A script image set with the allowed images of "
                                + "the sandbox wins over this one")), null, null);
    }

    @Override
    public void validateSettings(JsonNode settings) {
        image(settings);
    }

    /**
     * The image in force: the host's value when it has one, else the plugin setting. Throws
     * {@link IllegalArgumentException} for a setting that is not an image reference: the scripts then cannot run, they
     * do not use the sandbox container.
     */
    static Supplier<String> imageOf(ServiceRegistry services, PluginSettings values) {
        return () -> {
            if (!PluginSwitch.isOn(services, "dockerjs")) throw new IllegalArgumentException(PluginSwitch.refusal("dockerjs"));
            String host = services.lookup(ScriptImage.class).map(ScriptImage::image).orElse(null);
            if (host != null && !host.isBlank()) return host;
            return image(values.effective((String) null));
        };
    }

    /** The setting {@code image}; throws {@link IllegalArgumentException} when it is not an image reference. */
    static String image(JsonNode settings) {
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
        try {
            image(settings);
        } catch (IllegalArgumentException e) { // the plugin stays: each script fails with this message until it is changed
            LoggerFactory.getLogger(DockerJsPlugin.class).error("{}", e.getMessage());
        }
        Supplier<String> image = imageOf(services, registrar.pluginSettings());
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
