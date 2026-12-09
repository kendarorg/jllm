package org.kendar.llm.harness.auth;

/**
 * The cost budget of the user a model call is made for. The agent loop asks {@link #check} before each model turn and
 * reports the cost of the turn with {@link #charge} right after it. A run without a user (a single-user host) has no
 * budget. The budget is a guard on the cost <em>estimate</em>: one turn can overshoot the limit by its own cost.
 */
public interface BudgetGuard {

    /** No budget for anybody. */
    BudgetGuard NONE = new BudgetGuard() {
        @Override
        public Verdict check(String userId) {
            return Verdict.OK;
        }

        @Override
        public void charge(String userId, double costUsd, int unpricedTurns) {
        }
    };

    /**
     * What the guard decides before a turn.
     *
     * @param blocked the turn must not run
     * @param message what to tell the user (a reason when blocked, a notice otherwise); null = nothing to say
     */
    record Verdict(boolean blocked, String message) {
        public static final Verdict OK = new Verdict(false, null);

        public static Verdict blocked(String message) {
            return new Verdict(true, message);
        }

        public static Verdict warn(String message) {
            return new Verdict(false, message);
        }
    }

    /** The decision for the next turn of the user; {@link Verdict#OK} for a null or unknown user. */
    Verdict check(String userId);

    /** Adds the cost of a finished call to the user's spend. A null user, or a call that cost nothing, is ignored. */
    void charge(String userId, double costUsd, int unpricedTurns);
}
