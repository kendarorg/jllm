package org.kendar.llm.web.commons.limits;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * What the users did and how often a limit refused them, for the admin usage view; and which refusals were already
 * audited. {@link LocalUsageLedger} counts on one node since its start; {@link SharedUsageLedger} counts over the
 * cluster.
 */
public interface UsageLedger {

    /** The counts of {@link #usedOf}, in order. */
    List<String> USED = List.of("requests", "runs", "toolCalls", "sandboxMillis", "uploadBytes");

    /** Adds {@code amount} to one of {@link #USED} of the user (an action that was let through). */
    void count(String userId, String what, long amount);

    /** Every count of {@link #USED} of the user; 0 for none. */
    Map<String, Long> usedOf(String userId);

    /** A limit refused the owner (a user id). */
    void hit(String owner, String key);

    /** {@code {total, last, byKey}}: {@code last} an ISO instant, null when never. */
    Map<String, Object> hitsOf(String userId);

    /** The users with hits and their total. */
    Map<String, Long> hitTotals();

    /** Whether this is the first refusal of the owner and key in {@code window}: only that one is audited. */
    boolean firstInWindow(String owner, String key, Duration window);

    /** Drops everything of the user (deleted). Idempotent. */
    void forget(String userId);
}
