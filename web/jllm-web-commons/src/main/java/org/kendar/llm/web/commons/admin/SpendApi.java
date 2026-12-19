package org.kendar.llm.web.commons.admin;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.identity.SpendingManager;
import org.kendar.llm.web.commons.Api;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.users.UserBudgets;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The spend of the users against their budgets: {@code GET /api/me/usage} (own), {@code GET /api/admin/spend} and
 * {@code POST /api/admin/users/{id}/spend/reset} (administrators; the admin gate covers the paths). The cost is an
 * estimate from the provider prices; unpriced turns count as 0 and are reported.
 */
public class SpendApi {

    private static final Pattern KEY = Pattern.compile("total|[0-9]{4}-[0-9]{2}(-[0-9]{2})?|[0-9]{4}-W[0-9]{2}");

    private final UserRepository users;
    private final UserBudgets budgets;
    private final SpendingManager spend;
    private final AgentHarness harness;
    private final Clock clock;

    public SpendApi(UserRepository users, UserBudgets budgets, SpendingManager spend, AgentHarness harness,
                    Clock clock) {
        this.users = users;
        this.budgets = budgets;
        this.spend = spend;
        this.harness = harness;
        this.clock = clock;
    }

    /**
     * {@code GET /api/me/usage}: the caller's spend in the period of their budget (this month without a budget), the
     * limit, what remains, the end of the period and whether runs are blocked.
     */
    public Map<String, Object> usage(Principal principal) {
        User u = (principal == null ? java.util.Optional.<User>empty() : users.find(principal.id()))
                .orElseThrow(() -> new ApiException(401, "Sign in first"));
        Instant now = Instant.now(clock);
        var resolved = budgets.of(u);
        CostBudget.Period period = resolved.map(r -> r.budget().period()).orElse(CostBudget.Period.MONTH);
        String key = period.key(now);
        var s = spend.get(u.id(), key);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", period.json());
        out.put("periodKey", key);
        Instant end = period.end(now);
        out.put("periodEnd", end == null ? null : end.toString());
        out.put("spendUsd", s.costUsd());
        out.put("unpricedTurns", s.unpricedTurns());
        if (resolved.isEmpty()) {
            out.put("budget", null);
            out.put("limitUsd", null);
            out.put("remainingUsd", null);
            out.put("percentUsed", null);
            out.put("blocked", false);
            return out;
        }
        CostBudget b = resolved.get().budget();
        out.put("budget", budgetView(b, resolved.get().personal()));
        out.put("limitUsd", b.limitUsd());
        out.put("remainingUsd", Math.max(0, b.limitUsd() - s.costUsd()));
        out.put("percentUsed", percent(s.costUsd(), b.limitUsd()));
        out.put("blocked", b.action() == CostBudget.Action.BLOCK && s.costUsd() >= b.limitUsd());
        return out;
    }

    private static Map<String, Object> budgetView(CostBudget b, boolean personal) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("limitUsd", b.limitUsd());
        m.put("period", b.period().json());
        m.put("warnAtPercent", b.warnAtPercent());
        m.put("action", b.action().json());
        m.put("unpricedTurnUsd", b.unpricedTurnUsd());
        m.put("blockUnpriced", b.blockUnpriced());
        m.put("personal", personal);
        return m;
    }

    private static double percent(double used, double limit) {
        return Math.round(used / limit * 1000.0) / 10.0;
    }

    /** The key of the {@code period} parameter: a period name (default month), or a key such as {@code 2026-12}. */
    private String keyOf(String period, Instant now) {
        if (period == null || period.isBlank()) return CostBudget.Period.MONTH.key(now);
        String p = period.strip();
        if (KEY.matcher(p).matches()) return p;
        try {
            return CostBudget.Period.parse(p).key(now);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "'period' must be day, week, month, total or a key such as 2026-12");
        }
    }

    /**
     * {@code GET /api/admin/spend?period=}: every user's spend in the period (default the current month), highest
     * first: role, spend, unpriced turns and, when the user's budget is of the same kind of period, limit and percent.
     */
    public Map<String, Object> spendTable(String period) {
        Instant now = Instant.now(clock);
        String key = keyOf(period, now);
        Map<String, SpendingManager.Spend> spent = spend.list(key);
        List<Map<String, Object>> rows = new ArrayList<>();
        double total = 0;
        for (User u : users.all()) {
            var s = spent.getOrDefault(u.id(), SpendingManager.Spend.ZERO);
            total += s.costUsd();
            rows.add(row(u, s, key, now));
        }
        rows.sort(Comparator.comparingDouble((Map<String, Object> r) -> (Double) r.get("spendUsd")).reversed()
                .thenComparing(r -> (String) r.get("id")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", key);
        out.put("totalUsd", total);
        out.put("users", rows);
        return out;
    }

    private Map<String, Object> row(User u, SpendingManager.Spend s, String key, Instant now) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id());
        m.put("name", u.name());
        m.put("role", u.role());
        m.put("spendUsd", s.costUsd());
        m.put("unpricedTurns", s.unpricedTurns());
        var resolved = budgets.of(u);
        boolean same = resolved.isPresent() && resolved.get().budget().period().key(now).equals(key);
        m.put("budgetPeriod", resolved.map(r -> r.budget().period().json()).orElse(null));
        m.put("limitUsd", same ? resolved.get().budget().limitUsd() : null);
        m.put("percentUsed", same ? percent(s.costUsd(), resolved.get().budget().limitUsd()) : null);
        m.put("personalLimit", resolved.map(UserBudgets.Resolved::personal).orElse(false));
        return m;
    }

    /**
     * {@code POST /api/admin/users/{id}/spend/reset} {@code {period}}: sets the user's spend of the period back to zero
     * (default: the period of their budget, else the month). Audited.
     */
    public Map<String, Object> reset(String id, Map<String, Object> body) {
        User u = users.find(id).orElseThrow(() -> new ApiException(404, "Unknown user " + id));
        Instant now = Instant.now(clock);
        String p = Api.text(body, "period");
        String key = p == null || p.isBlank()
                ? budgets.of(u).map(r -> r.budget().period()).orElse(CostBudget.Period.MONTH).key(now)
                : keyOf(p, now);
        var before = spend.get(id, key);
        spend.reset(id, key);
        AdminAudit.emit(harness, AdminAudit.actor(), "user.spend.reset", id, key + " was $" + UserBudgets.money(before.costUsd()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("period", key);
        out.put("previousUsd", before.costUsd());
        return out;
    }
}
