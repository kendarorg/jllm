package org.kendar.llm.eval;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.kendar.llm.eval.report.TokenPricing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@Tag("unit")
class ReportPricingTest {

    @Test
    void noPriceMeansUnpriced() {
        assertNull(ReportPricing.fromSystemProperties());
    }

    @Test
    void pricesArePerMillionTokens() {
        System.setProperty("eval.price.input", "1000000");
        System.setProperty("eval.price.output", "2000000");
        try {
            TokenPricing p = ReportPricing.fromSystemProperties();
            assertEquals(3 + 2 * 4, p.estimate(3, 4, 0, 0), 1e-9);
        } finally {
            System.clearProperty("eval.price.input");
            System.clearProperty("eval.price.output");
        }
    }
}
