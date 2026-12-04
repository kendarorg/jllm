package org.kendar.llm.web.commons.users;

import org.kendar.llm.harness.auth.BudgetGuard;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.UserSpendRepository;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link BudgetGuard} from the role budget, the user's own limit and the spend ledger. Every charge goes to all four
 * period keys (day, week, month, total), so the period of a budget can change and the admin can look at any period.
 * Each user has their own allowance. The notice at {@code warnAtPercent} and the one at the limit are given once per
 * user and period (kept in memory: a restart may repeat one). A budget with {@code unpricedTurnUsd} adds that
 * amount for every turn of a model without pricing. When the ledger cannot be read a BLOCK budget fails closed ("Budget
 * cannot be verified right now"), a WARN budget fails open. Spend the ledger refuses is kept in memory, counted by
 * {@link #check} and written with the next successful call (lost if the server restarts first).
 */
public final class RoleBudgetGuard implements BudgetGuard {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RoleBudgetGuard.class);

    private final UserBudgets budgets;
    private final UserSpendRepository spend;
    private final Clock clock;
    private final Set<String> noticed = ConcurrentHashMap.newKeySet();
    /** Spend the ledger refused: user -> period key -> {cost, unpricedTurns}; guarded by itself. Lost on restart. */
    private final Map<String, Map<String, double[]>> pending = new ConcurrentHashMap<>();
    /** The last budget resolved per user, to fail closed when the budget cannot be resolved later. */
    private final Map<String, CostBudget> known = new ConcurrentHashMap<>();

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
        CostBudget b;
        try {
            var resolved = budgets.of(userId);
            if (resolved.isEmpty()) {
                known.remove(userId);
                return Verdict.OK;
            }
            b = resolved.get().budget();
            known.put(userId, b);
        } catch (RuntimeException e) { // boundary: the budget cannot be resolved
            // Unknown budget: fail closed only for a user known (from an earlier check or charge) to have a BLOCK
            // budget; for anybody else there is nothing known to enforce, so the turn goes on.
            CostBudget last = known.get(userId);
            if (last != null && last.action() == CostBudget.Action.BLOCK) {
                return unverifiable(userId, "budget", e);
            }
            log.warn("Budget of user {} cannot be resolved, the turn goes on: {}", userId, e.toString());
            return Verdict.OK;
        }
        String key = b.period().key(Instant.now(clock));
        double used;
        try {
            try {
                flush(userId);
            } catch (RuntimeException e) { // the pending spend stays counted below
                log.warn("Pending spend of user {} not written yet: {}", userId, e.toString());
            }
            used = spend.get(userId, key).costUsd() + pendingCost(userId, key);
        } catch (RuntimeException e) { // boundary: the ledger cannot be read
            if (b.action() == CostBudget.Action.BLOCK) return unverifiable(userId, key, e);
            log.warn("Budget check of user {} failed, the turn goes on (warn budget): {}", userId, e.toString());
            return Verdict.OK;
        }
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
    }

    /** Fail closed: a BLOCK budget that cannot be verified blocks the turn. Logged once per user and period key. */
    private Verdict unverifiable(String userId, String key, RuntimeException e) {
        if (noticed.add(userId + "|" + key + "|unverifiable")) {
            log.warn("Budget of user {} cannot be verified, the turn is blocked: {}", userId, e.toString());
        }
        return Verdict.blocked("Budget cannot be verified right now");
    }

    private double pendingCost(String userId, String key) {
        Map<String, double[]> m = pending.get(userId);
        if (m == null) return 0;
        synchronized (pending) {
            double[] v = m.get(key);
            return v == null ? 0 : v[0];
        }
    }

    /** Writes the spend that could not be written before; what fails again stays pending. */
    private void flush(String userId) {
        if (!pending.containsKey(userId)) return;
        synchronized (pending) {
            Map<String, double[]> m = pending.get(userId);
            if (m == null) return;
            for (var it = m.entrySet().iterator(); it.hasNext(); ) {
                var e = it.next();
                spend.add(userId, e.getKey(), e.getValue()[0], (int) e.getValue()[1]); // throws: the rest stays
                it.remove();
            }
            pending.remove(userId);
        }
    }

    private void keep(String userId, Instant now, double cost, int unpriced) {
        synchronized (pending) {
            Map<String, double[]> m = pending.computeIfAbsent(userId, k -> new java.util.HashMap<>());
            for (CostBudget.Period p : CostBudget.Period.values()) {
                double[] v = m.computeIfAbsent(p.key(now), k -> new double[2]);
                v[0] += cost;
                v[1] += unpriced;
            }
        }
    }

    private Verdict once(String userId, String periodKey, String level, String message) {
        return noticed.add(userId + "|" + periodKey + "|" + level) ? Verdict.warn(message) : Verdict.OK;
    }

    @Override
    public void charge(String userId, double costUsd, int unpricedTurns) {
        if (userId == null || (!(costUsd > 0) && unpricedTurns <= 0)) return;
        double perTurn = 0;
        if (unpricedTurns > 0) {
            try {
                perTurn = budgets.of(userId).map(r -> r.budget().unpricedTurnUsd()).orElse(0.0);
            } catch (RuntimeException e) { // boundary: no budget known, no surcharge
                log.warn("Budget of user {} not resolved, unpriced turns are charged $0: {}", userId, e.toString());
            }
        }
        double amount = Math.max(0, costUsd) + Math.max(0, unpricedTurns) * perTurn;
        int unpriced = Math.max(0, unpricedTurns);
        Instant now = Instant.now(clock);
        try {
            flush(userId);
            for (CostBudget.Period p : CostBudget.Period.values()) {
                spend.add(userId, p.key(now), amount, unpriced);
            }
        } catch (RuntimeException e) { // boundary: the run is already paid for; kept in memory and counted by check()
            // A partial write across the period keys is possible; the whole amount is kept, so a failure may count a
            // period twice (never less): the safe side of a budget.
            keep(userId, now, amount, unpriced);
            log.warn("Spend of user {} not recorded, kept in memory (lost on restart): {}", userId, e.toString());
        }
    }
}
