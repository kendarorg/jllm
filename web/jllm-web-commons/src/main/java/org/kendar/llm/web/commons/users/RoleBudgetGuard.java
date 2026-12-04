package org.kendar.llm.web.commons.users;

import org.kendar.llm.harness.auth.BudgetGuard;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.UserSpendRepository;

import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link BudgetGuard} from the role budget, the user's own limit and the spend ledger. Every charge goes to all four
 * period keys (day, week, month, total), so the period of a budget can change and the admin can look at any period.
 * Each user has their own allowance. The notice at {@code warnAtPercent} and the one at the limit are given once per
 * user and period (kept in memory: a restart may repeat one). A ledger that fails never stops a run: the problem is
 * logged and the turn goes on.
 */
public final class RoleBudgetGuard implements BudgetGuard {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RoleBudgetGuard.class);

    private final UserBudgets budgets;
    private final UserSpendRepository spend;
    private final Clock clock;
    private final Set<String> noticed = ConcurrentHashMap.newKeySet();

    private volatile java.util.function.BiConsumer<String, String> onBlocked = (user, message) -> { };

    /**
     * Reports a user blocked by the budget ({@code BLOCK} action): once per user and period, with the message the user
     * sees. The host raises it as the {@code budget.blocked} audit event; the guard also logs it as a warning.
     */
    public RoleBudgetGuard onBlocked(java.util.function.BiConsumer<String, String> listener) {
        this.onBlocked = listener == null ? (user, message) -> { } : listener;
        return this;
    }

    public RoleBudgetGuard(UserBudgets budgets, UserSpendRepository spend, Clock clock) {
        this.budgets = budgets;
        this.spend = spend;
        this.clock = clock;
    }

    @Override
    public Verdict check(String userId) {
        if (userId == null) return Verdict.OK;
        try {
            var resolved = budgets.of(userId);
            if (resolved.isEmpty()) return Verdict.OK;
            CostBudget b = resolved.get().budget();
            String key = b.period().key(Instant.now(clock));
            double used = spend.get(userId, key).costUsd();
            String what = "Budget of $" + UserBudgets.money(b.limitUsd()) + " " + UserBudgets.periodPhrase(b.period());
            if (used >= b.limitUsd()) {
                if (b.action() == CostBudget.Action.BLOCK) {
                    if (noticed.add(userId + "|" + key + "|blocked")) {
                        log.warn("User {} blocked by the cost budget: {}", userId, what + " used");
                        try {
                            onBlocked.accept(userId, what + " used");
                        } catch (RuntimeException e) { // boundary: an audit sink never changes the verdict
                            log.warn("Budget block of user {} not reported: {}", userId, e.toString());
                        }
                    }
                    return Verdict.blocked(what + " used");
                }
                return once(userId, key, "limit", what + " used (the runs go on)");
            }
            if (used * 100 >= b.warnAtPercent() * b.limitUsd()) {
                return once(userId, key, "warn", b.warnAtPercent() + "% of the " + what.substring(0, 1).toLowerCase()
                        + what.substring(1) + " is used");
            }
            return Verdict.OK;
        } catch (RuntimeException e) { // boundary: a broken ledger must not stop the runs
            log.warn("Budget check of user {} failed, the turn goes on: {}", userId, e.toString());
            return Verdict.OK;
        }
    }

    private Verdict once(String userId, String periodKey, String level, String message) {
        return noticed.add(userId + "|" + periodKey + "|" + level) ? Verdict.warn(message) : Verdict.OK;
    }

    @Override
    public void charge(String userId, double costUsd, int unpricedTurns) {
        if (userId == null || (!(costUsd > 0) && unpricedTurns <= 0)) return;
        try {
            Instant now = Instant.now(clock);
            for (CostBudget.Period p : CostBudget.Period.values()) {
                spend.add(userId, p.key(now), Math.max(0, costUsd), unpricedTurns);
            }
        } catch (RuntimeException e) { // boundary: the run is already paid for; the ledger miss is logged
            log.warn("Spend of user {} not recorded: {}", userId, e.toString());
        }
    }
}
