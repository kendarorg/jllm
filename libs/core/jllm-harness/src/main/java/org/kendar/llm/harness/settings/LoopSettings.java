package org.kendar.llm.harness.settings;

import org.kendar.llm.harness.HarnessConfig;

import java.util.List;
import java.util.Set;

/**
 * Run-loop guards; unset values keep the defaults of {@link HarnessConfig.Loop}.
 *
 * @param stuck  {@code enabled} (true), {@code repeat} (3), {@code alternationCycles} (3), {@code malformed} (3),
 *               {@code polling} (none), {@code wrapUp} (true), {@code confirm} (false)
 * @param verify {@code maxReentries} (3): times a STOP hook may send the agent back to work
 * @param innerCallsPerTurn (10) tool calls made by {@code run_js} scripts that cost one model turn of the turn budget;
 *                          zero or less turns the counting off
 * @param planFirst         (false) the main agent must call {@code todo_write} before the first tool that changes things
 * @param completion        {@code structured} (false): the main agent ends with a JSON result; {@code maxRetries} (2):
 *                          times a malformed one is sent back
 * @param turnExtension     the opt-in {@code request_more_turns} tool: {@code enabled} (false), {@code maxExtensions}
 *                          (3) per run, {@code maxTurnsPerExtension} (20); both caps must be positive
 */
public record LoopSettings(Stuck stuck, Verify verify, Integer innerCallsPerTurn, Boolean planFirst,
                           Completion completion, TurnExtension turnExtension) {
    public record TurnExtension(Boolean enabled, Integer maxExtensions, Integer maxTurnsPerExtension) {
    }

    public record Completion(Boolean structured, Integer maxRetries) {
    }

    public record Stuck(Boolean enabled, Integer repeat, Integer alternationCycles, Integer malformed,
                        List<String> polling, Boolean wrapUp, Boolean confirm) {
    }

    public record Verify(Integer maxReentries) {
    }

    HarnessConfig.Loop over(HarnessConfig.Loop d) {
        HarnessConfig.Stuck s = d.stuck();
        HarnessConfig.Stuck st = stuck == null ? s : new HarnessConfig.Stuck(
                stuck.enabled() != null ? stuck.enabled() : s.enabled(),
                stuck.repeat() != null ? stuck.repeat() : s.repeat(),
                stuck.alternationCycles() != null ? stuck.alternationCycles() : s.alternationCycles(),
                stuck.malformed() != null ? stuck.malformed() : s.malformed(),
                stuck.polling() != null ? Set.copyOf(stuck.polling()) : s.polling(),
                stuck.wrapUp() != null ? stuck.wrapUp() : s.wrapUp(),
                stuck.confirm() != null ? stuck.confirm() : s.confirm());
        HarnessConfig.Verify v = verify == null || verify.maxReentries() == null ? d.verify()
                : new HarnessConfig.Verify(verify.maxReentries());
        HarnessConfig.Completion c = completion == null ? d.completion() : new HarnessConfig.Completion(
                completion.structured() != null ? completion.structured() : d.completion().structured(),
                completion.maxRetries() != null ? completion.maxRetries() : d.completion().maxRetries());
        HarnessConfig.TurnExtension x = d.turnExtension();
        HarnessConfig.TurnExtension ext = turnExtension == null ? x : new HarnessConfig.TurnExtension(
                turnExtension.enabled() != null ? turnExtension.enabled() : x.enabled(),
                turnExtension.maxExtensions() != null ? turnExtension.maxExtensions() : x.maxExtensions(),
                turnExtension.maxTurnsPerExtension() != null ? turnExtension.maxTurnsPerExtension()
                        : x.maxTurnsPerExtension());
        return new HarnessConfig.Loop(st, v, innerCallsPerTurn != null ? innerCallsPerTurn : d.innerCallsPerTurn(),
                planFirst != null ? planFirst : d.planFirst(), c, ext);
    }
}
