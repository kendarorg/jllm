package org.kendar.llm.web.commons.admin;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The CSV cell of the usage and feedback exports: RFC 4180 quoting and no formula injection. */
class UsageCellTest {
    @Test
    void cellsAreQuotedAndFormulasNeutralised() {
        assertEquals("", UsageApi.cell(null));
        assertEquals("plain", UsageApi.cell("plain"));
        assertEquals("-3", UsageApi.cell(-3), "a number is not a formula");
        assertEquals("\"a,b\"", UsageApi.cell("a,b"));
        assertEquals("\"say \"\"hi\"\"\"", UsageApi.cell("say \"hi\""));
        assertEquals("'=1+1", UsageApi.cell("=1+1"));
        assertEquals("'@SUM(A1)", UsageApi.cell("@SUM(A1)"));
        assertEquals("'+cmd", UsageApi.cell("+cmd"));
    }
}
