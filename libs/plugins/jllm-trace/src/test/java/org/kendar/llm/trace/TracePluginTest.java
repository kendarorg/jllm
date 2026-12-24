package org.kendar.llm.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.commands.CustomCommand;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.SettingField;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.*;

class TracePluginTest {

    private final Map<HookEvent, Hook> hooks = new EnumMap<>(HookEvent.class);
    private final Map<String, CustomCommand> commands = new java.util.HashMap<>();

    /** The global values the registrar answers with. */
    private JsonNode values = JsonNodeFactory.instance.objectNode();

    private void install(TracePlugin plugin) {
        plugin.install(registrar());
    }

    private PluginRegistrar registrar() {
        return (PluginRegistrar) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (proxy, m, a) -> {
                    if (m.getName().equals("hook")) hooks.put((HookEvent) a[0], (Hook) a[1]);
                    if (m.getName().equals("pluginSettings")) {
                        return new org.kendar.llm.harness.plugin.PluginServices("trace", new TracePlugin().describe(), values,
                                new org.kendar.llm.harness.plugin.ServiceRegistry());
                    }
                    if (m.getName().equals("command")) commands.put((String) a[0], (CustomCommand) a[2]);
                    return proxy;
                });
    }

    private void fire(HookContext c) throws Exception {
        hooks.get(c.event()).run(c);
    }

    @Test
    void writesOneFilePerRunAndReadsItBack(@TempDir Path dir) throws Exception {
        install(new TracePlugin(dir));
        String chat = "chat/1:x"; // not a valid folder name as is
        fire(HookContext.before(HookEvent.PRE_AGENT, chat, HookContext.MAIN, "hi"));
        fire(HookContext.afterLlm(chat, HookContext.MAIN, "t", false, 120, new Usage(10, 5, 2, 1, 0, 0, 0, 0)));
        fire(HookContext.before(HookEvent.PRE_AGENT, chat, "explore", "sub"));
        fire(HookContext.postTool(chat, "read_file", null, "out", true, 7));
        fire(HookContext.after(HookEvent.POST_AGENT, chat, "explore", "x", true));
        fire(HookContext.after(HookEvent.POST_AGENT, chat, HookContext.MAIN, "done", false));

        TraceReader reader = new TraceReader(dir);
        List<Path> runs = reader.runs(chat);
        assertEquals(1, runs.size());
        List<TraceEvent> ev = TraceReader.read(runs.get(0));
        assertEquals(List.of("run_start", "agent_start", "llm", "agent_start", "tool", "agent_end", "agent_end"),
                ev.stream().map(TraceEvent::type).toList());
        TraceEvent llm = ev.get(2);
        assertEquals(120L, llm.durationMs());
        assertEquals(10L, llm.inputTokens());
        assertEquals(5L, llm.outputTokens());
        assertEquals(1, llm.depth());
        TraceEvent tool = ev.get(4);
        assertEquals("read_file", tool.tool());
        assertEquals(2, tool.depth());
        assertTrue(tool.isError());
        assertEquals(runs.get(0), reader.find(chat, ev.get(0).runId()).orElseThrow());
        assertTrue(TraceReader.format(ev).contains("llm calls 1, tool calls 1, errors 2"));
    }

    @Test
    void secondTurnIsANewRun(@TempDir Path dir) throws Exception {
        install(new TracePlugin(dir));
        for (int i = 0; i < 2; i++) {
            fire(HookContext.before(HookEvent.PRE_AGENT, "c", HookContext.MAIN, "p"));
            fire(HookContext.after(HookEvent.POST_AGENT, "c", HookContext.MAIN, "a", false));
        }
        assertEquals(2, new TraceReader(dir).runs("c").size());
    }

    @Test
    void traceCommand(@TempDir Path dir) throws Exception {
        install(new TracePlugin(dir));
        CustomCommand cmd = commands.get("/trace");
        assertEquals("No trace for this chat.", cmd.run("c", "", new ArrayList<>()));
        fire(HookContext.before(HookEvent.PRE_AGENT, "c", HookContext.MAIN, "p"));
        fire(HookContext.postTool("c", "shell", null, "o", false, 3));
        fire(HookContext.after(HookEvent.POST_AGENT, "c", HookContext.MAIN, "a", false));
        assertTrue(cmd.run("c", "", List.of()).contains("tool shell 3ms"));
        String list = cmd.run("c", "list", List.of());
        String id = list.substring(0, list.indexOf(' '));
        assertTrue(cmd.run("c", id, List.of()).contains("tool shell"));
        assertTrue(cmd.run("c", "nope", List.of()).startsWith("No run nope"));
    }

    @Test
    void tornLineIsSkipped(@TempDir Path dir) throws Exception {
        java.nio.file.Files.writeString(dir.resolve("a_b.jsonl"),
                "{\"ts\":\"t\",\"type\":\"llm\",\"depth\":1}\n{\"ts\":\"t\",\"ty");
        assertEquals(1, TraceReader.read(dir.resolve("a_b.jsonl")).size());
    }

    @Test
    void discoverableByServiceLoader() {
        assertTrue(ServiceLoader.load(HarnessPlugin.class).stream().anyMatch(p -> p.type() == TracePlugin.class));
    }

    private static JsonNode dir(String value) {
        return JsonNodeFactory.instance.objectNode().put("dir", value);
    }

    @Test
    void theDirectoryIsDeclaredWithTheDefaultInUse(@TempDir Path dir) {
        for (TracePlugin p : List.of(new TracePlugin(), new TracePlugin(dir))) {
            var fields = p.describe().fields();
            assertEquals(List.of("dir"), fields.stream().map(SettingField::key).toList());
            assertFalse(fields.get(0).restart());
            assertEquals(p.dir().toString(), fields.get(0).defaultValue().asText());
        }
    }

    @Test
    void theDirectoryOfTheSettingsIsCheckedAndUsed(@TempDir Path dir) {
        TracePlugin p = new TracePlugin(dir);
        assertThrows(IllegalArgumentException.class, () -> p.validateSettings(dir("a\0b")));
        p.validateSettings(dir(dir.resolve("t").toString()));
        assertEquals(dir, p.dir(), "a check changes nothing");
        values = dir(dir.resolve("t").toString());
        p.install(registrar(), values);
        assertEquals(dir.resolve("t").toAbsolutePath().normalize(), p.dir());
        values = dir(" ");
        p.install(registrar(), values);
        assertEquals(dir, p.dir());
    }

    @Test
    void aChangedDirectoryIsUsedByTheNextRun(@TempDir Path dir) throws Exception {
        var now = new java.util.concurrent.atomic.AtomicReference<>(dir(dir.resolve("a").toString()));
        var services = new org.kendar.llm.harness.plugin.ServiceRegistry();
        services.publish(org.kendar.llm.harness.plugin.PluginValues.class, new org.kendar.llm.harness.plugin.PluginValues() {
            @Override
            public JsonNode global(String pluginId) {
                return now.get();
            }

            @Override
            public List<Layer> overrides(String pluginId, String user, java.util.Set<String> roles) {
                return List.of();
            }
        });
        TracePlugin p = new TracePlugin(dir);
        var live = new org.kendar.llm.harness.plugin.PluginServices("trace", p.describe(), now.get(), services);
        p.install((PluginRegistrar) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PluginRegistrar.class},
                (proxy, m, a) -> m.getName().equals("pluginSettings") ? live : proxy), now.get());
        assertEquals(dir.resolve("a").toAbsolutePath().normalize(), p.dir());
        now.set(dir(dir.resolve("b").toString()));
        assertEquals(dir.resolve("b").toAbsolutePath().normalize(), p.dir());
    }
}
