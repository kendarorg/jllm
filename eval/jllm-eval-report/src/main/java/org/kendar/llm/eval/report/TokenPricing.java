package org.kendar.llm.eval.report;

/** Cost in USD of the tokens of one trial; the reports leave money out when no pricing is given. */
@FunctionalInterface
public interface TokenPricing {

    double estimate(long input, long output, long cacheRead, long cacheWrite);
}
