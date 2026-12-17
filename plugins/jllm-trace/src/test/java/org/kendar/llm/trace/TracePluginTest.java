package org.kendar.llm.trace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.commands.CustomCommand;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginRegistrar;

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

    private void install(TracePlugin plugin) {
        PluginRegistrar r = (PluginRegistrar) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (proxy, m, a) -> {
                    if (m.getName().equals("hook")) hooks.put((HookEvent) a[0], (Hook) a[1]);
                    if (m.getName().equals("command")) commands.put((String) a[0], (CustomCommand) a[2]);
                    return proxy;
                });
        plugin.install(r);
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
}
