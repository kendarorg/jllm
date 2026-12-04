package org.kendar.llm.harness.identity;

import java.util.Map;

/**
 * The spend ledger: the estimated cost a user has run up, per user and period. Kept apart from the chats, which users
 * can delete. A period key is {@code 2026-12} (month), {@code 2026-W49} (ISO week), {@code 2026-12-03} (day) or
 * {@code total}, in UTC ({@link CostBudget.Period#key}). Adds are atomic: concurrent adds never lose cost.
 */
public interface UserSpendRepository {

    /** The cost of a user in one period; {@code unpricedTurns} counts calls whose provider has no price. */
    record Spend(double costUsd, int unpricedTurns) {
        public static final Spend ZERO = new Spend(0, 0);
    }

    /** Adds to the spend of the user in the period (creating it). */
    void add(String userId, String periodKey, double costUsd, int unpricedTurns);

    /** The spend of the user in the period; {@link Spend#ZERO} when none. */
    Spend get(String userId, String periodKey);

    /** The spend of every user that has one in the period, by user id. */
    Map<String, Spend> list(String periodKey);

    /** Sets the spend of the user in the period back to zero (the entry is removed). */
    void reset(String userId, String periodKey);

    /** Removes every entry of the user (user removal and the expiry sweep). */
    void deleteUser(String userId);
}
