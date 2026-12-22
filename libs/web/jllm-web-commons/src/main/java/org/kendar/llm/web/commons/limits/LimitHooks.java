package org.kendar.llm.web.commons.limits;

import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookResult;

import java.util.function.Function;

/**
 * The limits that sit inside a run, as harness hooks: the start of a run ({@code PRE_AGENT} of the main agent: runs
 * per hour, runs at the same time), a tool call ({@code PRE_TOOL}: calls per day, sandbox time left) and the time a
 * sandbox command took ({@code POST_TOOL}). A refusal is a denial with a message the model and the user can read.
 * A chat without an owner is not limited.
 */
public final class LimitHooks {

    private final RateLimits limits;
    private final Function<String, String> ownerOf;

    /** @param ownerOf the user id owning a chat id; null when unknown */
    public LimitHooks(RateLimits limits, Function<String, String> ownerOf) {
        this.limits = limits;
        this.ownerOf = ownerOf;
    }

    private String owner(HookContext ctx) {
        return ctx.chatId() == null ? null : ownerOf.apply(ctx.chatId());
    }

    /** {@code PRE_AGENT}: only the main agent of a turn counts as a run. */
    public Hook preAgent() {
        return ctx -> {
            String user = owner(ctx);
            if (user == null || !HookContext.MAIN.equals(ctx.agent())) return HookResult.allow();
            var refusal = limits.beginRun(user);
            return refusal == null ? HookResult.allow() : HookResult.deny(refusal.message());
        };
    }

    /** {@code PRE_TOOL}. */
    public Hook preTool() {
        return ctx -> {
            String user = owner(ctx);
            if (user == null) return HookResult.allow();
            var refusal = limits.toolCall(user, ctx.tool());
            return refusal == null ? HookResult.allow() : HookResult.deny(refusal.message());
        };
    }

    /** {@code POST_TOOL}: the wall time of a sandbox command. */
    public Hook postTool() {
        return ctx -> {
            String user = owner(ctx);
            if (user != null && RateLimits.SANDBOX_TOOLS.contains(ctx.tool())) limits.sandboxTime(user, ctx.durationMs());
            return HookResult.allow();
        };
    }
}
