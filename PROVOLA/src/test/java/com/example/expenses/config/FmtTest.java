package com.example.expenses.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class FmtTest {

    private final Fmt fmt = new Fmt();

    @Test
    void moneyFormatsWithThousandsSeparatorAndTwoDecimals() {
        assertEquals("12,345.67", fmt.money(1234567));
        assertEquals("1,000.00", fmt.money(100000));
        assertEquals("999.99", fmt.money(99999));
        assertEquals("1,234,567,890.12", fmt.money(123456789012L));
    }

    @Test
    void moneyFormatsSmallAndZeroAmounts() {
        assertEquals("0.05", fmt.money(5));
        assertEquals("0.00", fmt.money(0));
        assertEquals("0.10", fmt.money(10));
        assertEquals("1.00", fmt.money(100));
    }

    @Test
    void moneyFormatsNegativeAmounts() {
        assertEquals("-12.34", fmt.money(-1234));
        assertEquals("-0.05", fmt.money(-5));
        assertEquals("-12,345.67", fmt.money(-1234567));
    }

    @Test
    void plainHasNoGroupingSeparator() {
        assertEquals("12.50", fmt.plain(1250));
        assertEquals("0.05", fmt.plain(5));
        assertEquals("0.00", fmt.plain(0));
        assertEquals("12345.67", fmt.plain(1234567));
        assertEquals("-0.05", fmt.plain(-5));
    }

    @Test
    void indentUsesThreeNonBreakingSpacesPerLevel() {
        assertEquals("", fmt.indent(0));
        assertEquals("\u00A0\u00A0\u00A0", fmt.indent(1));
        assertEquals("\u00A0\u00A0\u00A0\u00A0\u00A0\u00A0\u00A0\u00A0\u00A0", fmt.indent(3));
    }

    @Test
    void indentOfNegativeDepthIsEmpty() {
        assertEquals("", fmt.indent(-1));
    }
}
