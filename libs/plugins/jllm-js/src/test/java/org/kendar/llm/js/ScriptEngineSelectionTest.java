package org.kendar.llm.js;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.agent.AgentEvent;
import org.kendar.llm.harness.auth.ChatPrincipals;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.plugin.PluginServices;
import org.kendar.llm.harness.plugin.PluginValues;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolCatalog;
import org.kendar.llm.harness.tools.ToolContext;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.testsupport.HarnessTestSupport.*;

/** The engine SPI: registry, per-role strategy choice, fail-closed behaviour. */
class ScriptEngineSelectionTest {

    @TempDir
    Path base;

    /** An engine that records that it ran. */
    public static final class FakeEngine implements ScriptEngine {
        final String id;
        int runs;
        ScriptRequest last;
        boolean closed;

        FakeEngine(String id) {
            this.id = id;
        }

        @Override
        public String strategy() {
            return id;
        }

        @Override
        public String describe() {
            return "fake " + id;
        }

        @Override
        public JsResult run(ScriptRequest request) {
            runs++;
            last = request;
            return new JsResult(true, "\"" + id + "\"", "", null, false, null);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** Public with a public constructor so that ServiceLoader can create it. */
    public static final class ServiceProvider implements ScriptEngineProvider {
        @Override
        public String strategy() {
            return "svc";
        }

        @Override
        public ScriptEngine open(JsSettings settings) {
            return new FakeEngine("svc");
        }
    }

    private static ScriptEngineProvider provider(String id, FakeEngine engine) {
        return new ScriptEngineProvider() {
            @Override
            public String strategy() {
                return id;
            }

            @Override
            public ScriptEngine open(JsSettings settings) {
                return engine;
            }
        };
    }

    private static EngineSelector selector(JsSettings s, ScriptEngine inProcess, ScriptEngines reg) {
        return new EngineSelector(s, inProcess, "no GraalJS", reg);
    }

    private static JsSettings settings(String json) throws Exception {
        return JsSettings.from(new com.fasterxml.jackson.databind.ObjectMapper().readTree(json));
    }

    // ---- registry -------------------------------------------------------------------------------------------

    @Test
    void aRegisteredProviderIsFoundAndListed() {
        ScriptEngines reg = new ScriptEngines();
        reg.register(provider("container", new FakeEngine("container")));

        assertTrue(reg.find("container").isPresent());
        assertTrue(reg.find("other").isEmpty());
        assertTrue(reg.strategies().contains("container"));
    }

    @Test
    void reservedMalformedAndDuplicateIdsAreRejected() {
        ScriptEngines reg = new ScriptEngines();

        for (String id : List.of("isolated", "constrained", "in-process")) {
            assertThrows(IllegalArgumentException.class, () -> reg.register(provider(id, new FakeEngine(id))));
        }
        assertThrows(IllegalArgumentException.class, () -> reg.register(provider("Bad Id", new FakeEngine("x"))));
        reg.register(provider("container", new FakeEngine("container")));
        assertThrows(IllegalStateException.class, () -> reg.register(provider("container", new FakeEngine("c2"))));
    }

    @Test
    void providersListedInAServicesFileAreDiscovered() throws Exception {
        Path services = Files.createDirectories(base.resolve("META-INF/services"));
        Files.writeString(services.resolve(ScriptEngineProvider.class.getName()), ServiceProvider.class.getName() + "\n");
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader cl = new URLClassLoader(new URL[]{base.toUri().toURL()}, previous)) {
            Thread.currentThread().setContextClassLoader(cl);

            assertTrue(new ScriptEngines().find("svc").isPresent());
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    // ---- selection ------------------------------------------------------------------------------------------

    @Test
    void withoutSettingsEveryRunUsesTheInProcessEngine() throws Exception {
        FakeEngine inProcess = new FakeEngine("isolated");
        EngineSelector sel = selector(settings("{}"), inProcess, new ScriptEngines());

        assertSame(inProcess, sel.engine(JsSettings.defaults().strategy()));
        assertSame(inProcess, sel.engine("isolated"));
    }

    @Test
    void containerSelectedWithoutAPluginFailsClosed() throws Exception {
        FakeEngine inProcess = new FakeEngine("isolated");
        EngineSelector sel = selector(settings("{\"strategy\":\"container\"}"), inProcess, new ScriptEngines());

        ScriptEngineUnavailableException e = assertThrows(ScriptEngineUnavailableException.class,
                () -> sel.engine("container"));

        assertTrue(e.getMessage().contains("container") && e.getMessage().contains("no installed plugin"), e.getMessage());
        assertEquals(0, inProcess.runs, "no fallback");
    }

    @Test
    void aProviderThatCannotOpenFailsClosedToo() throws Exception {
        ScriptEngines reg = new ScriptEngines();
        reg.register(new ScriptEngineProvider() {
            @Override
            public String strategy() {
                return "container";
            }

            @Override
            public ScriptEngine open(JsSettings settings) {
                throw new ScriptEngineUnavailableException("Docker is not available");
            }
        });
        EngineSelector sel = selector(settings("{\"strategy\":\"container\"}"), new FakeEngine("isolated"), reg);

        ScriptEngineUnavailableException e = assertThrows(ScriptEngineUnavailableException.class,
                () -> sel.engine("container"));

        assertEquals("Docker is not available", e.getMessage());
    }

    @Test
    void theAdministratorCanBlockEveryInProcessStrategy() throws Exception {
        FakeEngine inProcess = new FakeEngine("isolated");
        FakeEngine container = new FakeEngine("container");
        ScriptEngines reg = new ScriptEngines();
        reg.register(provider("container", container));
        EngineSelector sel = selector(settings("{\"inProcessAllowed\":false}"), inProcess, reg);

        for (String s : List.of("in-process", "isolated", "constrained")) {
            ScriptEngineUnavailableException e = assertThrows(ScriptEngineUnavailableException.class,
                    () -> sel.engine(s));
            assertTrue(e.getMessage().contains("inProcessAllowed=false"), e.getMessage());
        }
        assertSame(container, sel.engine("container"));
        assertEquals(0, inProcess.runs);
    }

    @Test
    void withoutAnInProcessEngineTheInProcessStrategyFailsClosedAndNeverUsesAnother() throws Exception {
        FakeEngine container = new FakeEngine("container");
        ScriptEngines reg = new ScriptEngines();
        reg.register(provider("container", container));
        EngineSelector sel = new EngineSelector(settings("{}"), null, "GraalJS is not on the class path", reg);

        ScriptEngineUnavailableException e = assertThrows(ScriptEngineUnavailableException.class,
                () -> sel.engine("in-process"));

        assertTrue(e.getMessage().contains("GraalJS is not on the class path"), e.getMessage());
        assertEquals(0, container.runs);
    }


    // ---- the settings of each call ----------------------------------------------------------------------------

    /** The settings service of the harness over values a test changes, and run_js over two recording engines. */
    private final class PerCall {
        final FakeEngine inProcess = new FakeEngine("isolated");
        final FakeEngine container = new FakeEngine("container");
        final ObjectNode global = MAPPER.createObjectNode();
        final Map<String, String> strategyOfRole = new HashMap<>();
        final HarnessTool tool;

        PerCall() {
            ServiceRegistry services = new ServiceRegistry();
            services.publish(ChatPrincipals.class, chat -> new HarnessPrincipal("u-" + chat, Set.of(chat), Map.of()));
            services.publish(PluginValues.class, new PluginValues() {
                @Override
                public JsonNode global(String pluginId) {
                    return global;
                }

                @Override
                public List<Layer> overrides(String pluginId, String user, Set<String> roles) {
                    return roles.stream().filter(strategyOfRole::containsKey).map(r -> new Layer(SettingField.Level.ROLE,
                            MAPPER.createObjectNode().put("strategy", strategyOfRole.get(r))
                                    .put("maxInnerCalls", 7))).toList();
                }
            });
            ScriptEngines reg = new ScriptEngines();
            reg.register(provider("container", container));
            var installed = MAPPER.createObjectNode();
            tool = RunJsTool.create(new EngineSelector(JsSettings.from(installed), inProcess, "none", reg),
                    new PluginServices("js", new JsPlugin().describe(), installed, services), catalog(), "");
        }

        /** The chat's user has one role, named as the chat. */
        String run(String role) throws Exception {
            return tool.execute(new ToolContext(role, base), MAPPER.createObjectNode().put("code", "return 1"));
        }
    }

    private static ToolCatalog catalog() {
        return (ToolCatalog) Proxy.newProxyInstance(ToolCatalog.class.getClassLoader(), new Class<?>[]{ToolCatalog.class},
                (p, m, a) -> switch (m.getName()) {
                    case "tools" -> List.of();
                    case "jail" -> a[0];
                    default -> null;
                });
    }

    @Test
    void theStrategyOfARoleAppliesToItsUsersFromTheNextCall() throws Exception {
        PerCall c = new PerCall();
        assertTrue(c.run("ops").contains("isolated"));

        c.strategyOfRole.put("ops", "container");

        assertTrue(c.run("ops").contains("container"));
        assertTrue(c.run("dev").contains("isolated"), "another role keeps the global strategy");
        c.strategyOfRole.clear();
        assertTrue(c.run("ops").contains("isolated"), "reset: the global strategy again");
        c.global.put("strategy", "container");
        assertTrue(c.run("dev").contains("container"));
    }

    @Test
    void aStrategyThatCannotRunOrIsNotValidFailsTheCallAndNoEngineRuns() throws Exception {
        PerCall c = new PerCall();
        for (String bad : List.of("nobody", "Not An Id")) {
            c.strategyOfRole.put("ops", bad);
            String out = c.run("ops");
            assertTrue(out.startsWith("ok: false"), out);
        }
        assertEquals(0, c.inProcess.runs + c.container.runs, "no fallback");
    }

    @Test
    void theLimitsOfACallReachEveryEngineAndTheEngineSettingsStayThoseOfTheStart() throws Exception {
        PerCall c = new PerCall();
        c.global.put("maxWallSeconds", 42).put("engine", "constrained").put("inProcessAllowed", false);
        c.strategyOfRole.put("ops", "container");

        c.run("dev");
        c.run("ops");

        for (FakeEngine e : List.of(c.inProcess, c.container)) {
            assertEquals(42, e.last.limits().maxWallSeconds(), e.id);
            assertEquals(JsSettings.EngineChoice.ISOLATED, e.last.limits().engine(), e.id);
            assertTrue(e.last.limits().inProcessAllowed(), e.id);
            assertEquals(200, e.last.limits().maxInnerCalls(), "a role cannot set a field that is global only");
        }
    }

    // ---- end to end through the tool --------------------------------------------------------------------------

    @Test
    void runJsFailsClosedWhenContainerIsSelectedAndNoPluginProvidesIt() throws Exception {
        Path settings = base.resolve("settings.json");
        Files.writeString(settings, "{\"plugins\":{\"js\":{\"enabled\":true,\"settings\":"
                + "{\"engine\":\"constrained\",\"strategy\":\"container\"}}}}");
        var content = MAPPER.createArrayNode();
        content.addObject().put("type", "tool_use").put("id", "t1").put("name", "run_js").putObject("input")
                .put("code", "return 1+1;");
        ScriptedModel model = new ScriptedModel().enqueue(new org.kendar.llm.harness.llm.ModelResponse(content,
                "tool_use", new org.kendar.llm.harness.llm.Usage(10, 5, 0, 0, 0, 0, 0, 0)), text("ok"));
        AgentHarness h = new AgentHarnessBuilder().modelClient(model).config(config(base)).settings(settings)
                .plugin(new JsPlugin()).build();
        String chat = h.sessions().create(null).chatId();
        CountDownLatch done = new CountDownLatch(1);
        List<AgentEvent> events = Collections.synchronizedList(new ArrayList<>());
        h.subscribe(chat, 0, ev -> {
            events.add(ev);
            if (ev.type().equals("approval_request")) {
                h.resolveApproval(chat, ev.data().path("id").asText(), true, null, false, false);
            }
            if (ev.type().equals("run_finished")) done.countDown();
        });

        h.start(chat, "go");

        assertTrue(done.await(60, TimeUnit.SECONDS));
        String out = events.stream().filter(e -> e.type().equals("tool_result") && !e.data().has("parent"))
                .findFirst().orElseThrow().data().path("output").asText();
        assertTrue(out.contains("ok: false") && out.contains("container") && !out.contains("value: 2"), out);
    }
}
