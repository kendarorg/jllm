package org.kendar.llm.harness.identity;

import java.util.List;
import java.util.Map;

/**
 * The spend ledger and the admission of turns against it: the estimated cost a user has run up, per user and period.
 * Kept apart from the chats, which users can delete. A period key is {@code 2026-12} (month), {@code 2026-W49} (ISO
 * week), {@code 2026-12-03} (day) or {@code total}, in UTC ({@link CostBudget.Period#key}); every write goes to all
 * four keys of the moment of the call.
 *
 * <p>A turn is {@link #begin begun} before the model call: it is admitted while the recorded spend, provisional
 * amounts of turns in flight included, is below the limit (so one turn more than the limit is allowed), and a
 * provisional amount is added to every period key. {@link #settle} then replaces it with the real cost,
 * {@link #release} removes it. Admission and writes are atomic: concurrent turns, of one node or of several, never
 * lose cost and never all pass the same spend. A provisional amount left behind by a crash between {@code begin} and
 * {@code settle} stays counted until the spend is reset or the period ends.
 */
public interface SpendingManager {

    /** The cost of a user in one period; {@code unpricedTurns} counts calls whose provider has no price. */
    record Spend(double costUsd, int unpricedTurns) {
        public static final Spend ZERO = new Spend(0, 0);
    }

    /**
     * A turn begun by {@link #begin}.
     *
     * @param admitted false = refused, nothing was reserved
     * @param periodKeys the keys the provisional amount was added to
     * @param provisionalUsd the amount reserved
     * @param usedUsd the spend of the limit period before this turn (provisional amounts of other turns included)
     * @param unpricedTurns the unpriced turns of the limit period
     */
    record Admission(boolean admitted, String userId, List<String> periodKeys, double provisionalUsd, double usedUsd,
                     int unpricedTurns) {
    }

    /**
     * Admits the turn if the spend of {@code limitPeriodKey} is below {@code limitUsd}, and adds {@code provisionalUsd}
     * to every period key. {@code limitUsd} infinite = never refuses (a warn budget).
     */
    Admission begin(String userId, String limitPeriodKey, double limitUsd, double provisionalUsd);

    /** Adds {@code actualUsd - provisional} (may be negative) and the unpriced turns of a begun turn. */
    void settle(Admission admission, double actualUsd, int unpricedTurns);

    /** Removes the provisional amount of a begun turn (cancel, failure, retry). */
    void release(Admission admission);

    /** Adds the cost of a call outside a turn (summaries, compaction) to every period key, with no admission. */
    void add(String userId, double costUsd, int unpricedTurns);

    /** The spend of the user in the period; {@link Spend#ZERO} when none. */
    Spend get(String userId, String periodKey);

    /** The spend of every user that has one in the period, by user id. */
    Map<String, Spend> list(String periodKey);

    /** Sets the spend of the user in the period back to zero (the entry is removed). */
    void reset(String userId, String periodKey);

    /** Removes every entry of the user (user removal and the expiry sweep). */
    void deleteUser(String userId);
}
