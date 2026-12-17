package org.kendar.llm.js;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.agent.AgentEvent;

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
        return new EngineSelector(s, inProcess, "no GraalJS", reg, ctx -> Set.of());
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

        assertSame(inProcess, sel.engine(sel.strategyFor(Set.of("anyone"))));
        assertSame(inProcess, sel.engine("isolated"));
    }

    @Test
    void aRoleCanSelectAContributedStrategyOthersKeepInProcess() throws Exception {
        FakeEngine inProcess = new FakeEngine("isolated");
        FakeEngine container = new FakeEngine("container");
        ScriptEngines reg = new ScriptEngines();
        reg.register(provider("container", container));
        EngineSelector sel = selector(settings("{\"roleStrategies\":{\"ops\":\"container\"}}"), inProcess, reg);

        assertEquals("container", sel.strategyFor(Set.of("ops")));
        assertEquals("in-process", sel.strategyFor(Set.of("dev")));
        assertSame(container, sel.engine(sel.strategyFor(Set.of("ops"))));
        assertSame(inProcess, sel.engine(sel.strategyFor(Set.of("dev"))));
        assertEquals("container", sel.strategyFor(Set.of("dev", "ops")), "the stricter strategy wins");
        sel.close();
        assertTrue(container.closed);
    }

    @Test
    void containerSelectedWithoutAPluginFailsClosed() throws Exception {
        FakeEngine inProcess = new FakeEngine("isolated");
        EngineSelector sel = selector(settings("{\"strategy\":\"container\"}"), inProcess, new ScriptEngines());

        ScriptEngineUnavailableException e = assertThrows(ScriptEngineUnavailableException.class,
                () -> sel.engine(sel.strategyFor(Set.of())));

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
    void theRoleLookupSelectsThePerRoleStrategyPerCall() throws Exception {
        FakeEngine inProcess = new FakeEngine("isolated");
        FakeEngine container = new FakeEngine("container");
        ScriptEngines reg = new ScriptEngines();
        reg.register(provider("container", container));
        EngineSelector sel = new EngineSelector(settings("{\"roleStrategies\":{\"ops\":\"container\"}}"), inProcess,
                "none", reg, ctx -> "ops-chat".equals(ctx.chatId()) ? Set.of("ops") : Set.of("dev"));

        assertSame(container, sel.engineFor(new org.kendar.llm.harness.tools.ToolContext("ops-chat", base)));
        assertSame(inProcess, sel.engineFor(new org.kendar.llm.harness.tools.ToolContext("other", base)));
    }

    @Test
    void aRoleWithAContainerStrategyFailsClosedWhenNoProviderIsThere() throws Exception {
        EngineSelector sel = new EngineSelector(settings("{\"roleStrategies\":{\"ops\":\"container\"}}"),
                new FakeEngine("isolated"), "none", new ScriptEngines(), ctx -> Set.of("ops"));

        assertThrows(ScriptEngineUnavailableException.class,
                () -> sel.engineFor(new org.kendar.llm.harness.tools.ToolContext("c", base)));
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
        EngineSelector sel = new EngineSelector(settings("{}"), null, "GraalJS is not on the class path", reg,
                ctx -> Set.of());

        ScriptEngineUnavailableException e = assertThrows(ScriptEngineUnavailableException.class,
                () -> sel.engineFor(new org.kendar.llm.harness.tools.ToolContext("c", base)));

        assertTrue(e.getMessage().contains("GraalJS is not on the class path"), e.getMessage());
        assertEquals(0, container.runs);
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
