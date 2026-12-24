package org.kendar.llm.harness;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.commands.CustomCommand;
import org.kendar.llm.harness.error.ToolInputException;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.plugin.PluginSwitch;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.tools.DocumentReader;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolKind;
import org.kendar.llm.harness.tools.TruncationMode;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

/** What one plugin contributes, behind its {@link PluginSwitch}: asked at each call. */
record SwitchedPlugin(String id, ServiceRegistry services) {

    private boolean on() {
        return PluginSwitch.isOn(services, id);
    }

    CustomCommand command(CustomCommand c) {
        return (chatId, arg, history) -> on() ? c.run(chatId, arg, history) : PluginSwitch.refusal(id) + ".";
    }

    /** A hook that is off does nothing. The audit events are kept: they record the switch itself. */
    Hook hook(HookEvent event, Hook h) {
        return event == HookEvent.AUDIT ? h : ctx -> on() ? h.run(ctx) : HookResult.allow();
    }

    DocumentReader reader(DocumentReader r) {
        return new DocumentReader() {
            @Override
            public Set<String> extensions() {
                return r.extensions();
            }

            @Override
            public String extract(InputStream in, String fileName) throws IOException {
                if (!on()) throw new IOException(PluginSwitch.refusal(id) + ": " + fileName + " cannot be read");
                return r.extract(in, fileName);
            }
        };
    }

    HarnessTool tool(HarnessTool t) {
        return new HarnessTool() {
            @Override
            public String name() {
                return t.name();
            }

            @Override
            public String description() {
                return t.description();
            }

            @Override
            public JsonNode inputSchema() {
                return t.inputSchema();
            }

            @Override
            public String group() {
                return t.group();
            }

            @Override
            public ToolKind kind() {
                return t.kind();
            }

            @Override
            public String status() {
                return on() ? t.status() : "switched off";
            }

            @Override
            public TruncationMode truncation() {
                return t.truncation();
            }

            @Override
            public boolean enabledByDefault() {
                return t.enabledByDefault();
            }

            @Override
            public String execute(ToolContext ctx, JsonNode input) throws Exception {
                if (!on()) throw new ToolInputException(PluginSwitch.refusal(id) + ": do not call " + t.name() + " again");
                return t.execute(ctx, input);
            }

            @Override
            public String preview(ToolContext ctx, JsonNode input) {
                return t.preview(ctx, input);
            }
        };
    }
}
