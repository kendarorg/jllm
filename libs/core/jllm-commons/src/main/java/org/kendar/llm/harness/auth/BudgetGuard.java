package org.kendar.llm.harness.auth;

/**
 * The cost budget of the user a model call is made for. The agent loop calls {@link #begin} before each model turn,
 * then {@link #settle} with the cost of the turn, or {@link #release} when the turn did not complete. Cost outside a
 * turn (summaries, compaction) goes to {@link #add}. A run without a user (a single-user host) has no budget. A turn
 * is admitted while the recorded spend, turns in flight included, is below the limit: one turn more is allowed, so
 * the budget can be overshot by the excess of the last admitted turn. The budget is a guard on the cost
 * <em>estimate</em>.
 */
public interface BudgetGuard {

    /** No budget for anybody. */
    BudgetGuard NONE = new BudgetGuard() {
        @Override
        public Admission begin(String userId) {
            return Admission.OK;
        }

        @Override
        public void settle(Admission admission, double costUsd, int unpricedTurns) {
        }

        @Override
        public void release(Admission admission) {
        }

        @Override
        public void add(String userId, double costUsd, int unpricedTurns) {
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

    /**
     * A turn admitted (or refused) by {@link #begin}.
     *
     * @param userId the user of the turn; null = none
     * @param verdict the decision
     * @param ticket what the guard needs to settle or release the turn; null = nothing was reserved
     */
    record Admission(String userId, Verdict verdict, Object ticket) {
        public static final Admission OK = new Admission(null, Verdict.OK, null);

        public boolean blocked() {
            return verdict.blocked();
        }

        public String message() {
            return verdict.message();
        }
    }

    /**
     * Decides atomically whether the next turn of the user may run, and reserves it. {@link Verdict#OK} for a null or
     * unknown user. A turn that is not blocked must be ended with {@link #settle} or {@link #release}.
     */
    Admission begin(String userId);

    /** Replaces the reservation of the turn with its real cost. */
    void settle(Admission admission, double costUsd, int unpricedTurns);

    /** Gives the reservation of a turn back (cancel, failure, retry): the turn did not cost anything. */
    void release(Admission admission);

    /** Adds the cost of a call outside a turn to the user's spend. A null user, or a call that cost nothing, is ignored. */
    void add(String userId, double costUsd, int unpricedTurns);
}
