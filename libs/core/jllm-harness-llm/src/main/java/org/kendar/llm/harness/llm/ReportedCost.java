package org.kendar.llm.harness.llm;

/**
 * The cost in USD a provider reported for the model call running on this thread (a gateway header), set by a client
 * and read by {@link PricingModelClient}, which prefers it over the local estimate. Lives for one call.
 */
public final class ReportedCost {
    private static final ThreadLocal<Double> COST = new ThreadLocal<>();

    private ReportedCost() {
    }

    static void clear() {
        COST.remove();
    }

    /** Ignores negative and non-finite values. */
    public static void report(double usd) {
        if (usd >= 0 && Double.isFinite(usd)) COST.set(usd);
    }

    /** The reported cost, or null when the provider reported none. */
    static Double get() {
        return COST.get();
    }
}
