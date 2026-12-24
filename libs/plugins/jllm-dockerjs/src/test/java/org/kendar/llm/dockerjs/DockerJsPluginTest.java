package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginServices;
import org.kendar.llm.harness.plugin.PluginValues;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.sandbox.ContainerExec;
import org.kendar.llm.harness.sandbox.ScriptImage;
import org.kendar.llm.js.JsSettings;
import org.kendar.llm.js.ScriptEngine;
import org.kendar.llm.js.ScriptEngineUnavailableException;
import org.kendar.llm.js.ScriptEngines;

import java.lang.reflect.Proxy;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class DockerJsPluginTest {

    @Test
    void installRegistersTheContainerStrategyInTheSharedRegistry() {
        ServiceRegistry services = new ServiceRegistry();
        PluginRegistrar registrar = (PluginRegistrar) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (proxy, method, args) -> {
                    if (method.getName().equals("services")) return services;
                    return method.getReturnType().isInstance(proxy) ? proxy : null;
                });
        DockerJsPlugin plugin = new DockerJsPlugin();
        assertEquals("dockerjs", plugin.id());
        try {
            plugin.install(registrar, JsonNodeFactory.instance.objectNode());
            assertTrue(ScriptEngines.shared().find("container").isPresent());
            plugin.install(registrar, JsonNodeFactory.instance.objectNode()); // a second install is a no-op
        } finally {
            ScriptEngines.shared().unregister("container");
        }
    }

    @Test
    void providerFailsClosedWithoutADockerSandbox() {
        ContainerScriptProvider p = new ContainerScriptProvider(Optional::empty, () -> null);
        assertEquals("container", p.strategy());
        ScriptEngineUnavailableException e = assertThrows(ScriptEngineUnavailableException.class,
                () -> p.open(JsSettings.defaults()));
        assertTrue(e.getMessage().contains("does not fall back"));
    }

    @Test
    void providerOpensAnEngineWhenTheSandboxIsThere() {
        ContainerScriptProvider p = new ContainerScriptProvider(() -> Optional.of(new TransportTestContainers()), () -> null);
        try (ScriptEngine e = p.open(JsSettings.defaults())) {
            assertEquals("container", e.strategy());
        }
    }

    /** A sandbox that is never used. */
    private static final class TransportTestContainers implements ContainerExec {
        @Override
        public Exec start(String chatId, String image, String user, java.util.List<String> command) {
            throw new UnsupportedOperationException();
        }

        @Override
        public org.kendar.llm.harness.sandbox.DockerCommandRunner.Result run(String chatId, String image, String user, java.util.List<String> command,
                                                                             java.time.Duration timeout) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void restart(String chatId, String image) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void imageSettingIsEmptyByDefaultAndValidated() {
        var json = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        assertNull(DockerJsPlugin.image(json.objectNode()));
        assertNull(DockerJsPlugin.image(json.objectNode().put("image", "  ")));
        assertNull(DockerJsPlugin.image(null));
        assertEquals("jllm-sandbox:js", DockerJsPlugin.image(json.objectNode().put("image", " jllm-sandbox:js ")));
        String digest = "repo/js@sha256:" + "a".repeat(64);
        assertEquals(digest, DockerJsPlugin.image(json.objectNode().put("image", digest)));
        for (String bad : new String[]{"-x", "a b", "img;rm", "repo/js@sha256:abc", "$(x)"}) {
            assertThrows(IllegalArgumentException.class, () -> DockerJsPlugin.image(json.objectNode().put("image", bad)), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> DockerJsPlugin.image(json.objectNode().put("image", 5)));
    }

    /** The settings service over a value a test changes. */
    private static org.kendar.llm.harness.plugin.PluginSettings values(ServiceRegistry services,
                                                                       com.fasterxml.jackson.databind.JsonNode global) {
        services.publish(PluginValues.class, new PluginValues() {
            @Override
            public com.fasterxml.jackson.databind.JsonNode global(String pluginId) {
                return global;
            }

            @Override
            public java.util.List<Layer> overrides(String pluginId, String user, java.util.Set<String> roles) {
                return java.util.List.of();
            }
        });
        return new PluginServices("dockerjs", new DockerJsPlugin().describe(), JsonNodeFactory.instance.objectNode(), services);
    }

    @Test
    void theHostsImageWinsOverTheSettingWhichIsReadAtEachScript() {
        ServiceRegistry services = new ServiceRegistry();
        var global = JsonNodeFactory.instance.objectNode();
        String[] host = {null};
        services.publish(ScriptImage.class, () -> host[0]);
        var image = DockerJsPlugin.imageOf(services, values(services, global));

        assertNull(image.get(), "the sandbox container");
        global.put("image", "from-setting:1");
        assertEquals("from-setting:1", image.get());
        host[0] = "from-web:2";
        assertEquals("from-web:2", image.get());
        host[0] = " ";
        assertEquals("from-setting:1", image.get());
    }

    @Test
    void anInvalidSettingFailsClosedUnlessTheHostHasAnImage() {
        ServiceRegistry services = new ServiceRegistry();
        var image = DockerJsPlugin.imageOf(services, values(services, JsonNodeFactory.instance.objectNode().put("image", "a b")));

        assertThrows(IllegalArgumentException.class, image::get);
        String[] host = {" "};
        services.publish(ScriptImage.class, () -> host[0]);
        assertThrows(IllegalArgumentException.class, image::get, "a blank host value does not hide an invalid setting");
        host[0] = "ok:1";
        assertEquals("ok:1", image.get());
    }

    @Test
    void theDescriptorDeclaresTheImageAndTheCheckRefusesWhatIsNoReference() {
        DockerJsPlugin plugin = new DockerJsPlugin();
        var fields = plugin.describe().fields();
        assertEquals(java.util.List.of("image"), fields.stream().map(SettingField::key).toList());
        assertFalse(fields.get(0).restart());
        assertNull(fields.get(0).defaultValue());
        plugin.validateSettings(JsonNodeFactory.instance.objectNode());
        assertThrows(IllegalArgumentException.class,
                () -> plugin.validateSettings(JsonNodeFactory.instance.objectNode().put("image", "a b")));
    }
}
