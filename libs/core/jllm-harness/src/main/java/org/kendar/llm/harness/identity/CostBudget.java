package org.kendar.llm.harness.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.Locale;
import java.util.Set;

/**
 * The {@code cost-budget} setting of a role: every user of the role has their own allowance of {@code limitUsd} per
 * {@code period} (UTC); it is never a shared pool.
 *
 * @param limitUsd      finite, greater than 0
 * @param period        the budget period
 * @param warnAtPercent 1..100: the notice appears when the spend reaches this share of the limit
 * @param action        what happens when the limit is reached
 * @param unpricedTurnUsd finite, at least 0: the cost charged for each turn of a model without pricing (whose real
 *                      cost is unknown); 0 = such turns are free for the budget
 * @param blockUnpriced once a turn of a model without pricing is recorded in the budget period, the next turns are
 *                      refused (the budget cannot be enforced); false = they are allowed (the default)
 */
public record CostBudget(double limitUsd, Period period, int warnAtPercent, Action action, double unpricedTurnUsd,
                         boolean blockUnpriced) {

    /** Default share of the limit at which the warning appears. */
    public static final int DEFAULT_WARN_AT_PERCENT = 80;
    private static final Set<String> KEYS = Set.of("limitUsd", "period", "warnAtPercent", "action",
            "unpricedTurnUsd", "blockUnpriced");

    public enum Period {
        DAY, WEEK, MONTH, TOTAL;

        /** {@code 2026-12-03}, {@code 2026-W49}, {@code 2026-12}, {@code total}, all in UTC. */
        public String key(Instant at) {
            LocalDate d = at.atZone(ZoneOffset.UTC).toLocalDate();
            return switch (this) {
                case DAY -> d.toString();
                case WEEK -> String.format(Locale.ROOT, "%04d-W%02d", d.get(IsoFields.WEEK_BASED_YEAR),
                        d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
                case MONTH -> String.format(Locale.ROOT, "%04d-%02d", d.getYear(), d.getMonthValue());
                case TOTAL -> "total";
            };
        }

        /** The moment the period of {@code at} ends; null for {@link #TOTAL}. */
        public Instant end(Instant at) {
            LocalDate d = at.atZone(ZoneOffset.UTC).toLocalDate();
            LocalDate next = switch (this) {
                case DAY -> d.plusDays(1);
                case WEEK -> d.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
                case MONTH -> d.withDayOfMonth(1).plusMonths(1);
                case TOTAL -> null;
            };
            return next == null ? null : next.atStartOfDay().toInstant(ZoneOffset.UTC);
        }

        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** @throws IllegalArgumentException for a name other than day, week, month, total */
        public static Period parse(String v) {
            String s = v == null ? "" : v.strip().toLowerCase(Locale.ROOT);
            for (Period p : values()) {
                if (p.json().equals(s)) return p;
            }
            throw new IllegalArgumentException("'period' must be day, week, month or total");
        }
    }

    public enum Action {
        BLOCK, WARN;

        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public CostBudget {
        if (!Double.isFinite(unpricedTurnUsd) || unpricedTurnUsd < 0) {
            throw new IllegalArgumentException("'unpricedTurnUsd' must be a number of at least 0");
        }
        if (!Double.isFinite(limitUsd) || limitUsd <= 0) {
            throw new IllegalArgumentException("'limitUsd' must be a number greater than 0");
        }
        if (period == null) throw new IllegalArgumentException("'period' is required");
        if (action == null) throw new IllegalArgumentException("'action' is required");
        if (warnAtPercent < 1 || warnAtPercent > 100) {
            throw new IllegalArgumentException("'warnAtPercent' must be a whole number from 1 to 100");
        }
    }

    /**
     * Strict read of the setting value: {@code limitUsd} is required; {@code period} defaults to month,
     * {@code warnAtPercent} to {@value #DEFAULT_WARN_AT_PERCENT}, {@code action} to block, {@code unpricedTurnUsd} to 0,
     * {@code blockUnpriced} to false.
     *
     * @throws IllegalArgumentException on an unknown key or a value out of range
     */
    public static CostBudget parse(JsonNode n) {
        String name = Role.COST_BUDGET;
        if (n == null || !n.isObject()) throw new IllegalArgumentException("'" + name + "' must be an object");
        for (String k : (Iterable<String>) n::fieldNames) {
            if (!KEYS.contains(k)) throw new IllegalArgumentException("'" + name + "': unknown key '" + k + "'");
        }
        JsonNode limit = n.get("limitUsd");
        if (limit == null || !limit.isNumber()) {
            throw new IllegalArgumentException("'" + name + "': 'limitUsd' must be a number greater than 0");
        }
        Period period = Period.MONTH;
        JsonNode p = n.get("period");
        if (p != null && !p.isNull()) period = Period.parse(p.isTextual() ? p.asText() : null);
        int warn = DEFAULT_WARN_AT_PERCENT;
        JsonNode w = n.get("warnAtPercent");
        if (w != null && !w.isNull()) {
            if (!w.isIntegralNumber() || !w.canConvertToInt()) {
                throw new IllegalArgumentException("'" + name + "': 'warnAtPercent' must be a whole number from 1 to 100");
            }
            warn = w.asInt();
        }
        Action action = Action.BLOCK;
        JsonNode a = n.get("action");
        if (a != null && !a.isNull()) {
            String v = a.isTextual() ? a.asText().strip().toLowerCase(Locale.ROOT) : "";
            action = switch (v) {
                case "block" -> Action.BLOCK;
                case "warn" -> Action.WARN;
                default -> throw new IllegalArgumentException("'" + name + "': 'action' must be block or warn");
            };
        }
        double unpriced = 0;
        JsonNode u = n.get("unpricedTurnUsd");
        if (u != null && !u.isNull()) {
            if (!u.isNumber()) {
                throw new IllegalArgumentException("'" + name + "': 'unpricedTurnUsd' must be a number of at least 0");
            }
            unpriced = u.asDouble();
        }
        boolean blockUnpriced = false;
        JsonNode bu = n.get("blockUnpriced");
        if (bu != null && !bu.isNull()) {
            if (!bu.isBoolean()) {
                throw new IllegalArgumentException("'" + name + "': 'blockUnpriced' must be true or false");
            }
            blockUnpriced = bu.asBoolean();
        }
        return new CostBudget(limit.asDouble(), period, warn, action, unpriced, blockUnpriced);
    }

    /** The stored form: every key, explicit. */
    public ObjectNode toJson() {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("limitUsd", limitUsd);
        o.put("period", period.json());
        o.put("warnAtPercent", warnAtPercent);
        o.put("action", action.json());
        o.put("unpricedTurnUsd", unpricedTurnUsd);
        o.put("blockUnpriced", blockUnpriced);
        return o;
    }

    /** The same budget with another limit (the per-user override). */
    public CostBudget withLimit(double limit) {
        return new CostBudget(limit, period, warnAtPercent, action, unpricedTurnUsd, blockUnpriced);
    }
}
