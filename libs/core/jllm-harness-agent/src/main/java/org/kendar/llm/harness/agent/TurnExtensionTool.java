package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.SimpleTool;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolKind;

/**
 * {@code request_more_turns}: the model asks for more turns when its budget is nearly used and the work is going
 * somewhere. Offered only when {@code loop.turnExtension.enabled} is set; the caps are the run's. Scripts cannot call
 * it (group {@code Agents}), and the user's tool filter applies to it like to any tool.
 */
final class TurnExtensionTool implements HarnessTool {
    static final String NAME = "request_more_turns";

    private static final com.fasterxml.jackson.databind.JsonNode SCHEMA = SimpleTool.schema(
            "turns:integer", "How many more turns you need",
            "reason", "What is left to do and why it needs more turns");

    private final int maxTurns;

    /** @param maxTurns the configured turn budget of a run, named to the model so it asks in time */
    TurnExtensionTool(int maxTurns) {
        this.maxTurns = maxTurns;
    }

    @Override public String name() { return NAME; }

    @Override
    public String description() {
        return "Ask for more turns when the turn budget (" + maxTurns + " turns unless the caller set another) is "
                + "nearly used and the task is progressing but not finished. A reply always tells the turns used and the "
                + "limit. The number of extensions and the turns of each are capped, and a request may be cut down or refused; "
                + "when it is refused, finish with what you have.";
    }

    @Override public JsonNode inputSchema() { return SCHEMA; }

    @Override public String group() { return "Agents"; }

    @Override public ToolKind kind() { return ToolKind.READ_ONLY; }

    @Override
    public String execute(ToolContext ctx, JsonNode input) {
        if (!(ctx.scope() instanceof LoopRunScope scope)) return "No turn budget to extend here.";
        return scope.requestTurns(ctx.chatId(), input.path("turns").asInt(0), input.path("reason").asText(""));
    }
}
