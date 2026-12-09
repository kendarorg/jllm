package org.kendar.llm.harness.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessTestSupport.Events;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.auth.BudgetGuard;
import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.Identity;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/** The cost budget in the loop: checked before each model turn, charged after it, for the run's principal only. */
class BudgetGuardLoopTest {

    @TempDir
    Path base;

    /** Records every call; {@code verdict} decides what the check answers. */
    private static final class Guard implements BudgetGuard {
        final List<String> checks = Collections.synchronizedList(new ArrayList<>());
        final List<String> charges = Collections.synchronizedList(new ArrayList<>());
        volatile Function<String, Verdict> verdict = u -> Verdict.OK;

        @Override
        public Verdict check(String userId) {
            checks.add(String.valueOf(userId));
            return verdict.apply(userId);
        }

        @Override
        public void charge(String userId, double costUsd, int unpricedTurns) {
            charges.add(userId + ":" + costUsd + ":" + unpricedTurns);
        }
    }

    private Rig rig(Guard guard) {
        Rig rig = new Rig(base);
        rig.register(tool("echo", "Files", ToolKind.READ_ONLY, (c, in) -> "echoed"));
        rig.identity(new Identity(null, principal -> UserPolicy.ALL, null, chat -> "u").withBudget(guard));
        return rig;
    }

    private static org.kendar.llm.harness.llm.ModelResponse priced(org.kendar.llm.harness.llm.ModelResponse r,
                                                                  double cost, int unpriced) {
        return new org.kendar.llm.harness.llm.ModelResponse(r.content(), r.stopReason(),
                new Usage(10, 5, 0, 0, 0, cost, unpriced));
    }

    private void run(Rig rig, String chat, Events ev) {
        CallerScope.run(HarnessPrincipal.of("u"), () -> rig.loop.run(chat, "go", ev, () -> false, null));
    }

    @Test
    void aBlockedUserGetsTheErrorAndNoModelCall() {
        Guard guard = new Guard();
        guard.verdict = u -> BudgetGuard.Verdict.blocked("Budget of $50 for this month used");
        Rig rig = rig(guard);
        Events ev = new Events();

        run(rig, rig.newChat(), ev);

        assertTrue(rig.model.requests.isEmpty(), "the model is never called");
        assertEquals(1, ev.ofType("error").size());
        assertEquals("Budget of $50 for this month used", ev.ofType("error").get(0).path("message").asText());
        assertTrue(guard.charges.isEmpty());
        assertEquals(List.of("u"), guard.checks);
    }

    @Test
    void everyTurnIsCheckedBeforeAndChargedAfterWithItsOwnCost() {
        Guard guard = new Guard();
        Rig rig = rig(guard);
        rig.model.enqueue(priced(toolUse("t1", "echo", "{}"), 0.25, 0), priced(text("done"), 0.5, 1));
        Events ev = new Events();

        run(rig, rig.newChat(), ev);

        assertEquals(2, rig.model.requests.size());
        assertEquals(List.of("u", "u"), guard.checks);
        assertEquals(List.of("u:0.25:0", "u:0.5:1"), guard.charges);
    }

    @Test
    void theBudgetCanStopARunBetweenTwoTurns() {
        Guard guard = new Guard();
        guard.verdict = u -> guard.charges.isEmpty() ? BudgetGuard.Verdict.OK
                : BudgetGuard.Verdict.blocked("Budget of $1 for this day used");
        Rig rig = rig(guard);
        rig.model.enqueue(priced(toolUse("t1", "echo", "{}"), 2, 0), priced(text("never"), 0, 0));
        Events ev = new Events();

        run(rig, rig.newChat(), ev);

        assertEquals(1, rig.model.requests.size(), "the second turn is refused, one turn can overshoot");
        assertEquals("Budget of $1 for this day used", ev.ofType("error").get(0).path("message").asText());
    }

    @Test
    void aNoticeIsShownAsAWarningAndTheRunGoesOn() {
        Guard guard = new Guard();
        guard.verdict = u -> guard.checks.size() == 1 ? BudgetGuard.Verdict.warn("80% used") : BudgetGuard.Verdict.OK;
        Rig rig = rig(guard);
        rig.model.enqueue(priced(text("hi"), 0.1, 0));
        Events ev = new Events();

        run(rig, rig.newChat(), ev);

        assertEquals(1, rig.model.requests.size());
        assertTrue(ev.ofType("warning").stream().anyMatch(w -> "80% used".equals(w.path("message").asText())));
        assertTrue(ev.ofType("error").isEmpty());
    }

    @Test
    void aRunWithNoPrincipalAsksTheGuardWithNull() {
        Guard guard = new Guard();
        Rig rig = rig(guard);
        rig.model.enqueue(priced(text("hi"), 0.1, 0));

        rig.loop.run(rig.newChat(), "go", new Events(), () -> false, null);

        assertEquals(List.of("null"), guard.checks);
        assertEquals(List.of("null:0.1:0"), guard.charges, "the guard ignores a null user");
    }
}
