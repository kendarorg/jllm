package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.auth.UserLimits;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.Role;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The {@code cost-budget} role setting and the per-user {@code budgetUsd}: validation, defaults, UTC period keys. */
class CostBudgetTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static CostBudget parse(String json) throws Exception {
        return CostBudget.parse(M.readTree(json));
    }

    @Test
    void aMinimalValueGetsTheDefaults() throws Exception {
        CostBudget b = parse("{\"limitUsd\": 50}");
        assertEquals(new CostBudget(50, CostBudget.Period.MONTH, 80, CostBudget.Action.BLOCK, 0, false), b);
        assertEquals(b, CostBudget.parse(b.toJson()), "the stored form reads back");
    }

    @Test
    void everyKeyIsRead() throws Exception {
        CostBudget b = parse("{\"limitUsd\": 2.5, \"period\": \"week\", \"warnAtPercent\": 50, \"action\": \"warn\"}");
        assertEquals(new CostBudget(2.5, CostBudget.Period.WEEK, 50, CostBudget.Action.WARN, 0, false), b);
    }

    @Test
    void blockUnpricedDefaultsToFalseAlsoForBlockAndRoundTrips() throws Exception {
        CostBudget d = parse("{\"limitUsd\": 5, \"action\": \"block\"}");
        assertFalse(d.blockUnpriced());
        CostBudget b = parse("{\"limitUsd\": 5, \"blockUnpriced\": true}");
        assertTrue(b.blockUnpriced());
        assertEquals(b, CostBudget.parse(b.toJson()));
        assertTrue(b.withLimit(9).blockUnpriced());
        assertFalse(CostBudget.parse(d.toJson()).blockUnpriced());
        for (String bad : List.of("{\"limitUsd\": 5, \"blockUnpriced\": \"yes\"}",
                "{\"limitUsd\": 5, \"blockUnpriced\": 1}")) {
            assertThrows(IllegalArgumentException.class, () -> parse(bad), bad);
        }
    }

    @Test
    void unpricedTurnUsdRoundTripsAndIsValidated() throws Exception {
        CostBudget b = parse("{\"limitUsd\": 5, \"unpricedTurnUsd\": 0.02}");
        assertEquals(0.02, b.unpricedTurnUsd(), 1e-12);
        assertEquals(b, CostBudget.parse(b.toJson()));
        assertEquals(0.02, b.withLimit(9).unpricedTurnUsd(), 1e-12);
        assertEquals(0, parse("{\"limitUsd\": 5}").unpricedTurnUsd());
        for (String bad : List.of("{\"limitUsd\": 5, \"unpricedTurnUsd\": -0.1}",
                "{\"limitUsd\": 5, \"unpricedTurnUsd\": \"1\"}")) {
            assertThrows(IllegalArgumentException.class, () -> parse(bad), bad);
        }
        assertThrows(IllegalArgumentException.class,
                () -> new CostBudget(5, CostBudget.Period.DAY, 80, CostBudget.Action.BLOCK, Double.NaN, false));
        assertThrows(IllegalArgumentException.class,
                () -> new CostBudget(5, CostBudget.Period.DAY, 80, CostBudget.Action.BLOCK, Double.POSITIVE_INFINITY, false));
    }

    @Test
    void invalidValuesAreRefused() {
        for (String bad : List.of("{}", "{\"limitUsd\": 0}", "{\"limitUsd\": -1}", "{\"limitUsd\": \"5\"}",
                "{\"limitUsd\": 5, \"period\": \"year\"}", "{\"limitUsd\": 5, \"period\": 3}",
                "{\"limitUsd\": 5, \"warnAtPercent\": 0}", "{\"limitUsd\": 5, \"warnAtPercent\": 101}",
                "{\"limitUsd\": 5, \"warnAtPercent\": 7.5}", "{\"limitUsd\": 5, \"action\": \"stop\"}",
                "{\"limitUsd\": 5, \"limit\": 1}", "[]", "5", "\"x\"")) {
            assertThrows(IllegalArgumentException.class, () -> parse(bad), bad);
        }
        assertThrows(IllegalArgumentException.class,
                () -> new CostBudget(Double.POSITIVE_INFINITY, CostBudget.Period.DAY, 80, CostBudget.Action.BLOCK, 0, false));
        assertThrows(IllegalArgumentException.class,
                () -> new CostBudget(Double.NaN, CostBudget.Period.DAY, 80, CostBudget.Action.BLOCK, 0, false));
    }

    @Test
    void theRoleExposesItAndIgnoresAStoredInvalidValue() throws Exception {
        Role r = new Role("dev", List.of("*"), false, "ask", false, Map.of(),
                Map.of(Role.COST_BUDGET, M.readTree("{\"limitUsd\": 30, \"period\": \"day\"}")));
        assertEquals(30, r.costBudget().limitUsd());
        assertEquals(CostBudget.Period.DAY, r.costBudget().period());
        Role bad = r.withSetting(Role.COST_BUDGET, M.readTree("{\"limitUsd\": -3}"));
        assertNull(bad.costBudget());
        assertNull(r.withSetting(Role.COST_BUDGET, null).costBudget());
    }

    @Test
    void periodKeysAreUtcAndIsoWeeks() {
        Instant t = Instant.parse("2026-12-03T23:59:59Z");
        assertEquals("2026-12-03", CostBudget.Period.DAY.key(t));
        assertEquals("2026-W49", CostBudget.Period.WEEK.key(t));
        assertEquals("2026-12", CostBudget.Period.MONTH.key(t));
        assertEquals("total", CostBudget.Period.TOTAL.key(t));
        // the ISO week belongs to the year of its Thursday
        assertEquals("2026-W53", CostBudget.Period.WEEK.key(Instant.parse("2027-01-01T00:00:00Z")));
        assertEquals("2027-W01", CostBudget.Period.WEEK.key(Instant.parse("2027-01-04T00:00:00Z")));
        assertEquals("2026-12-31", CostBudget.Period.DAY.key(Instant.parse("2026-12-31T23:30:00Z")));
        assertEquals("2027-01-01", CostBudget.Period.DAY.key(Instant.parse("2027-01-01T00:00:00Z")));
    }

    @Test
    void periodsEndAtTheNextBoundary() {
        Instant t = Instant.parse("2026-12-03T10:00:00Z"); // a Thursday
        assertEquals(Instant.parse("2026-12-04T00:00:00Z"), CostBudget.Period.DAY.end(t));
        assertEquals(Instant.parse("2026-12-07T00:00:00Z"), CostBudget.Period.WEEK.end(t));
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"), CostBudget.Period.MONTH.end(t));
        assertNull(CostBudget.Period.TOTAL.end(t));
    }

    @Test
    void theUserOverrideIsAPositiveFiniteNumber() throws Exception {
        assertEquals(12.5, UserLimits.fromJson(M.readTree("{\"budgetUsd\": 12.5}")).budgetUsd());
        assertFalse(UserLimits.fromJson(M.readTree("{\"budgetUsd\": 12.5}")).isEmpty());
        assertEquals(12.5, UserLimits.fromJson(M.readTree("{\"budgetUsd\": 12.5}")).toJson().path("budgetUsd").asDouble());
        assertNull(UserLimits.fromJson(M.readTree("{\"budgetUsd\": null}")).budgetUsd());
        for (String bad : List.of("{\"budgetUsd\": 0}", "{\"budgetUsd\": -1}", "{\"budgetUsd\": \"5\"}",
                "{\"budgetUsd\": true}")) {
            assertThrows(IllegalArgumentException.class, () -> UserLimits.fromJson(M.readTree(bad)), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> new UserLimits(null, null, null, null, null, Double.NaN));
    }
}
