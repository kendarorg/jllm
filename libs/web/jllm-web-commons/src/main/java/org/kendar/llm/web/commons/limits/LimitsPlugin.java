package org.kendar.llm.web.commons.limits;

import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;

/** Installs the {@link LimitHooks} into the harness: start of a run, tool calls, sandbox time. */
public final class LimitsPlugin implements HarnessPlugin {

    public static final String ID = "rate-limits";

    private final LimitHooks hooks;

    public LimitsPlugin(LimitHooks hooks) {
        this.hooks = hooks;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public PluginDescriptor describe() {
        return PluginDescriptor.of("Rate limits: applies the limits of the role of each user to the runs, the tool "
                + "calls and the sandbox time. The limits are set per role.");
    }

    @Override
    public void install(PluginRegistrar registrar) {
        registrar.hook(HookEvent.PRE_AGENT, hooks.preAgent());
        registrar.hook(HookEvent.PRE_TOOL, hooks.preTool());
        registrar.hook(HookEvent.POST_TOOL, hooks.postTool());
    }
}
