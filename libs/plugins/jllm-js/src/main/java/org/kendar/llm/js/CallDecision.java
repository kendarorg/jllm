package org.kendar.llm.js;

/** What the policy decided for one script call; also the audit vocabulary. */
public enum CallDecision {
    /** Executed and succeeded. */
    ALLOWED,
    /** The call number was already answered: the earlier outcome was returned, nothing executed. */
    REPLAYED,
    /** Refused by the gate, a permission rule, a hook or the user. */
    REFUSED,
    /** The tool is not on the allow list. Alertable: a real script cannot produce it. */
    NOT_ALLOWED,
    /** The call budget of the run is used up. */
    BUDGET,
    /** The tool ran and failed. */
    FAILED,
    /** Out of sequence number, or a redelivery that differs from the first delivery. Alertable. */
    FORGED;

    /** True for the decisions that mean a script (or runner) did something it could not do legitimately. */
    public boolean alertable() {
        return this == NOT_ALLOWED || this == FORGED;
    }
}
