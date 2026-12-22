package org.kendar.llm.harness.spring;

import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookEvent;

import java.util.Objects;

/**
 * A {@link Hook} bean with the event it runs on: {@code new HarnessHookRegistration(HookEvent.PRE_TOOL, ctx -> ...)}.
 * A hook has no event of its own, so a bare {@code Hook} bean is not registered. The hooks run in bean order
 * ({@code @Order}), after the hooks of plugins and the ones the harness adds itself.
 */
public record HarnessHookRegistration(HookEvent event, Hook hook) {

    public HarnessHookRegistration {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(hook, "hook");
    }
}
