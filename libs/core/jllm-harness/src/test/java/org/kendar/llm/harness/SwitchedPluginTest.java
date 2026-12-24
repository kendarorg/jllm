package org.kendar.llm.harness;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.error.ToolInputException;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.plugin.PluginSwitch;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.tools.DocumentReader;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.SimpleTool;
import org.kendar.llm.harness.tools.ToolKind;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** A plugin that is switched off refuses its calls, and works again when it is back on. */
class SwitchedPluginTest {

    private final AtomicBoolean on = new AtomicBoolean(true);
    private final SwitchedPlugin gate = gate();

    private SwitchedPlugin gate() {
        ServiceRegistry services = new ServiceRegistry();
        services.publish(PluginSwitch.class, id -> !id.equals("notes") || on.get());
        return new SwitchedPlugin("notes", services);
    }

    @Test
    void theToolStaysInTheListAndRefuses() throws Exception {
        HarnessTool plain = new SimpleTool("note", "Keeps a note", SimpleTool.schema("text", "The note"), "Notes",
                ToolKind.OTHER, (ctx, in) -> "kept", (ctx, in) -> "preview");
        HarnessTool tool = gate.tool(plain);
        var in = JsonNodeFactory.instance.objectNode();
        assertEquals("kept", tool.execute(null, in));
        on.set(false);
        assertTrue(assertThrows(ToolInputException.class, () -> tool.execute(null, in)).getMessage().contains("notes"));
        assertEquals(List.of(plain.name(), plain.description(), plain.inputSchema(), plain.group(), plain.kind(),
                        plain.truncation(), plain.enabledByDefault()),
                List.of(tool.name(), tool.description(), tool.inputSchema(), tool.group(), tool.kind(), tool.truncation(),
                        tool.enabledByDefault()), "what the model sees does not change");
        on.set(true);
        assertEquals("kept", tool.execute(null, in));
    }

    @Test
    void commandsHooksAndReadersFollowTheSwitchButTheAuditIsKept() throws Exception {
        var command = gate.command((chat, arg, history) -> "ran");
        var hook = gate.hook(HookEvent.PRE_TOOL, c -> HookResult.deny("no"));
        var audit = gate.hook(HookEvent.AUDIT, c -> HookResult.deny("not recorded"));
        DocumentReader reader = gate.reader(new DocumentReader() {
            @Override
            public Set<String> extensions() {
                return Set.of("x");
            }

            @Override
            public String extract(InputStream in, String fileName) {
                return "text";
            }
        });
        InputStream none = new ByteArrayInputStream(new byte[0]);
        assertEquals("ran", command.run("c", "", List.of()));
        assertTrue(hook.run(null).denied());
        assertEquals("text", reader.extract(none, "a.x"));
        on.set(false);
        assertTrue(command.run("c", "", List.of()).contains("switched off"));
        assertFalse(hook.run(null).denied());
        assertTrue(audit.run(null).denied());
        assertEquals(Set.of("x"), reader.extensions());
        assertThrows(IOException.class, () -> reader.extract(none, "a.x"));
    }
}
