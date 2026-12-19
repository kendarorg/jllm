package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.sandbox.ContainerExec;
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
        assertNull(DockerJsPlugin.initialImage(json.objectNode()));
        assertNull(DockerJsPlugin.initialImage(json.objectNode().put("image", "  ")));
        assertNull(DockerJsPlugin.initialImage(null));
        assertEquals("jllm-sandbox:js", DockerJsPlugin.initialImage(json.objectNode().put("image", " jllm-sandbox:js ")));
        String digest = "repo/js@sha256:" + "a".repeat(64);
        assertEquals(digest, DockerJsPlugin.initialImage(json.objectNode().put("image", digest)));
        for (String bad : new String[]{"-x", "a b", "img;rm", "repo/js@sha256:abc", "$(x)"}) {
            assertThrows(IllegalArgumentException.class, () -> DockerJsPlugin.initialImage(json.objectNode().put("image", bad)), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> DockerJsPlugin.initialImage(json.objectNode().put("image", 5)));
    }

    @Test
    void theHostsImageOverridesTheSettingAndAnInvalidSettingFailsClosed() {
        ServiceRegistry services = new ServiceRegistry();
        var image = DockerJsPlugin.imageOf(services, "from-setting:1", null);
        assertEquals("from-setting:1", image.get());
        services.publish(org.kendar.llm.harness.sandbox.ScriptImage.class, () -> "from-web:2");
        assertEquals("from-web:2", image.get());

        ServiceRegistry empty = new ServiceRegistry();
        var invalid = DockerJsPlugin.imageOf(empty, null, "bad image");
        assertThrows(IllegalStateException.class, invalid::get);
        empty.publish(org.kendar.llm.harness.sandbox.ScriptImage.class, () -> " ");
        assertThrows(IllegalStateException.class, invalid::get, "a blank host value does not hide an invalid setting");
        ServiceRegistry web = new ServiceRegistry();
        web.publish(org.kendar.llm.harness.sandbox.ScriptImage.class, () -> "ok:1");
        assertEquals("ok:1", DockerJsPlugin.imageOf(web, null, "bad image").get());
    }
}
