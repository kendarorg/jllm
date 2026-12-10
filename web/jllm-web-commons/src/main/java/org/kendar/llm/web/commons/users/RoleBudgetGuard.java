package org.kendar.llm.web.commons.users;

import org.kendar.llm.harness.auth.BudgetGuard;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.SpendingManager;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link BudgetGuard} from the role budget, the user's own limit and the {@link SpendingManager}. Every charge goes to
 * all four period keys (day, week, month, total), so the period of a budget can change and the admin can look at any
 * period. Each user has their own allowance. {@link #begin} lets the manager admit the turn atomically: a turn starts
 * while the spend, turns in flight included, is below the limit, so one turn more than the limit is allowed. The
 * provisional amount reserved for the turn is the user's average turn cost in the period (in memory), at least 1% of
 * the limit. The notice at {@code warnAtPercent} and the one at the limit are given once per user and period (kept in
 * memory: a restart may repeat one). A budget with {@code unpricedTurnUsd} adds that amount for every turn of a model
 * without pricing. When the ledger cannot be read a BLOCK budget fails closed ("Budget cannot be verified right now"),
 * a WARN budget fails open. Cost the ledger refuses to settle is lost, the provisional amount stays counted.
 */
public final class RoleBudgetGuard implements BudgetGuard {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RoleBudgetGuard.class);

    /** The least provisional amount of a turn, as a share of the limit. */
    private static final double MIN_PROVISIONAL_SHARE = 0.01;

    private final UserBudgets budgets;
    private final SpendingManager spend;
    private final Clock clock;
    private final Set<String> noticed = ConcurrentHashMap.newKeySet();
    /** The last budget resolved per user, to fail closed when the budget cannot be resolved later. */
    private final Map<String, CostBudget> known = new ConcurrentHashMap<>();
    /** The turns settled per user in the current limit period, for the provisional amount. */
    private final Map<String, Average> averages = new ConcurrentHashMap<>();

    private volatile java.util.function.BiConsumer<String, String> onBlocked = (user, message) -> { };

    private record Average(String periodKey, double sumUsd, int turns) {
        double mean() {
            return turns == 0 ? 0 : sumUsd / turns;
        }
    }

    /** What {@link #settle} needs: the reservation and the period the average is kept for. */
    private record Ticket(SpendingManager.Admission admission, String periodKey) {
    }

    /**
     * Reports a user blocked by the budget ({@code BLOCK} action): once per user and period, with the message the user
     * sees. The host raises it as the {@code budget.blocked} audit event; the guard also logs it as a warning.
     */
    public RoleBudgetGuard onBlocked(java.util.function.BiConsumer<String, String> listener) {
        this.onBlocked = listener == null ? (user, message) -> { } : listener;
        return this;
    }

    public RoleBudgetGuard(UserBudgets budgets, SpendingManager spend, Clock clock) {
        this.budgets = budgets;
        this.spend = spend;
        this.clock = clock;
    }

    @Override
    public Admission begin(String userId) {
        if (userId == null) return Admission.OK;
        CostBudget b;
        try {
            var resolved = budgets.of(userId);
            if (resolved.isEmpty()) {
                known.remove(userId);
                return new Admission(userId, Verdict.OK, null);
            }
            b = resolved.get().budget();
            known.put(userId, b);
        } catch (RuntimeException e) { // boundary: the budget cannot be resolved
            // Unknown budget: fail closed only for a user known (from an earlier begin or settle) to have a BLOCK
            // budget; for anybody else there is nothing known to enforce, so the turn goes on.
            CostBudget last = known.get(userId);
            if (last != null && last.action() == CostBudget.Action.BLOCK) {
                return refused(userId, unverifiable(userId, "budget", e));
            }
            log.warn("Budget of user {} cannot be resolved, the turn goes on: {}", userId, e.toString());
            return new Admission(userId, Verdict.OK, null);
        }
        boolean block = b.action() == CostBudget.Action.BLOCK;
        String key = b.period().key(Instant.now(clock));
        String what = "Budget of $" + UserBudgets.money(b.limitUsd()) + " " + UserBudgets.periodPhrase(b.period());
        if (b.blockUnpriced()) {
            int unpriced;
            try {
                unpriced = spend.get(userId, key).unpricedTurns();
            } catch (RuntimeException e) { // boundary: the ledger cannot be read
                return unreadable(userId, key, block, e);
            }
            if (unpriced > 0) {
                // the model of a turn is known only after the call: the first unpriced turn of the period runs, the
                // next ones are refused (an admin resets the spend, or prices the provider)
                String message = what + " cannot be enforced: a model without pricing was used";
                if (noticed.add(userId + "|" + key + "|unpriced")) {
                    log.warn("User {} blocked: {}", userId, message);
                    report(userId, message);
                }
                return refused(userId, Verdict.blocked(message));
            }
        }
        SpendingManager.Admission admission;
        try {
            admission = spend.begin(userId, key, block ? b.limitUsd() : Double.POSITIVE_INFINITY,
                    provisional(userId, key, b));
        } catch (RuntimeException e) { // boundary: the ledger cannot be written
            return unreadable(userId, key, block, e);
        }
        if (!admission.admitted()) {
            if (noticed.add(userId + "|" + key + "|blocked")) {
                log.warn("User {} blocked by the cost budget: {}", userId, what + " used");
                report(userId, what + " used");
            }
            return refused(userId, Verdict.blocked(what + " used"));
        }
        double used = admission.usedUsd();
        Verdict verdict = Verdict.OK;
        if (used >= b.limitUsd()) {
            verdict = once(userId, key, "limit", what + " used (the runs go on)");
        } else if (used * 100 + 1e-9 >= b.warnAtPercent() * b.limitUsd()) {
            verdict = once(userId, key, "warn", b.warnAtPercent() + "% of the " + what.substring(0, 1).toLowerCase()
                    + what.substring(1) + " is used");
        }
        return new Admission(userId, verdict, new Ticket(admission, key));
    }

    private static Admission refused(String userId, Verdict verdict) {
        return new Admission(userId, verdict, null);
    }

    /** The ledger cannot be used: a BLOCK budget fails closed, a WARN budget lets the turn go on. */
    private Admission unreadable(String userId, String key, boolean block, RuntimeException e) {
        if (block) return refused(userId, unverifiable(userId, key, e));
        log.warn("Budget check of user {} failed, the turn goes on (warn budget): {}", userId, e.toString());
        return new Admission(userId, Verdict.OK, null);
    }

    private void report(String userId, String message) {
        try {
            onBlocked.accept(userId, message);
        } catch (RuntimeException e) { // boundary: an audit sink never changes the verdict
            log.warn("Budget block of user {} not reported: {}", userId, e.toString());
        }
    }

    /** Fail closed: a BLOCK budget that cannot be verified blocks the turn. Logged once per user and period key. */
    private Verdict unverifiable(String userId, String key, RuntimeException e) {
        if (noticed.add(userId + "|" + key + "|unverifiable")) {
            log.warn("Budget of user {} cannot be verified, the turn is blocked: {}", userId, e.toString());
        }
        return Verdict.blocked("Budget cannot be verified right now");
    }

    /** The user's average turn in the period, never less than a share of the limit. */
    private double provisional(String userId, String key, CostBudget b) {
        double floor = b.limitUsd() * MIN_PROVISIONAL_SHARE;
        Average a = averages.get(userId);
        return a != null && a.periodKey().equals(key) ? Math.max(floor, a.mean()) : floor;
    }

    private Verdict once(String userId, String periodKey, String level, String message) {
        return noticed.add(userId + "|" + periodKey + "|" + level) ? Verdict.warn(message) : Verdict.OK;
    }

    @Override
    public void settle(Admission admission, double costUsd, int unpricedTurns) {
        String userId = admission.userId();
        if (userId == null) return;
        int unpriced = Math.max(0, unpricedTurns);
        double amount = amount(userId, costUsd, unpriced);
        if (!(admission.ticket() instanceof Ticket t)) {
            write(userId, amount, unpriced); // nothing was reserved (no budget, or the ledger was down)
            return;
        }
        try {
            spend.settle(t.admission(), amount, unpriced);
        } catch (RuntimeException e) { // boundary: the run is already paid for; the provisional amount stays counted
            log.warn("Spend of user {} not settled, the provisional amount stays counted: {}", userId, e.toString());
            return;
        }
        if (amount > 0) {
            averages.merge(userId, new Average(t.periodKey(), amount, 1), (old, now) -> old.periodKey().equals(
                    now.periodKey()) ? new Average(now.periodKey(), old.sumUsd() + amount, old.turns() + 1) : now);
        }
    }

    @Override
    public void release(Admission admission) {
        if (!(admission.ticket() instanceof Ticket t)) return;
        try {
            spend.release(t.admission());
        } catch (RuntimeException e) { // boundary: the provisional amount stays counted
            log.warn("Reservation of user {} not released, it stays counted: {}", admission.userId(), e.toString());
        }
    }

    @Override
    public void add(String userId, double costUsd, int unpricedTurns) {
        if (userId == null || (!(costUsd > 0) && unpricedTurns <= 0)) return;
        int unpriced = Math.max(0, unpricedTurns);
        write(userId, amount(userId, costUsd, unpriced), unpriced);
    }

    private void write(String userId, double amount, int unpriced) {
        if (!(amount > 0) && unpriced <= 0) return;
        try {
            spend.add(userId, amount, unpriced);
        } catch (RuntimeException e) { // boundary: the call is already paid for
            log.warn("Spend of user {} not recorded: {}", userId, e.toString());
        }
    }

    /** The cost of a turn plus the surcharge of its unpriced calls. */
    private double amount(String userId, double costUsd, int unpriced) {
        double perTurn = 0;
        if (unpriced > 0) {
            try {
                perTurn = budgets.of(userId).map(r -> r.budget().unpricedTurnUsd()).orElse(0.0);
            } catch (RuntimeException e) { // boundary: no budget known, no surcharge
                log.warn("Budget of user {} not resolved, unpriced turns are charged $0: {}", userId, e.toString());
            }
        }
        return Math.max(0, costUsd) + unpriced * perTurn;
    }
}
