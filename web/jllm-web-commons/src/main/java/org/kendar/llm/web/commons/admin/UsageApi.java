package org.kendar.llm.web.commons.admin;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.identity.UserSpendRepository;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.UserActivity;
import org.kendar.llm.web.commons.limits.RateLimits;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The admin view of usage per user ({@code GET /api/admin/usage}, CSV export {@code /api/admin/usage.csv}; the admin gate
 * covers the paths). One row per user, from what the host already keeps:
 * <ul>
 *   <li>{@code estimatedCostUsd}, {@code unpricedTurns}: the spend ledger ({@link UserSpendRepository}) in the period;
 *       an estimate from the provider prices;</li>
 *   <li>{@code inputTokens}, {@code outputTokens}, {@code chats}: the counters of the chats the user owns now (a
 *       deleted chat takes its tokens with it);</li>
 *   <li>{@code runs}, {@code toolCalls}, {@code requests}, {@code sandboxMinutes}, {@code uploadBytes}: the counters of
 *       {@link RateLimits} since this node started, whatever the limits are;</li>
 *   <li>{@code limitHits} (total and by key), {@code lastSeen}: also since this node started ({@link UserActivity}).</li>
 * </ul>
 * Cost and tokens answer the period; the process counters have no period (they say so in {@code counters}).
 */
public class UsageApi {

    private static final Pattern KEY = Pattern.compile("total|[0-9]{4}-[0-9]{2}(-[0-9]{2})?|[0-9]{4}-W[0-9]{2}");

    private final UserRepository users;
    private final UserSpendRepository spend;
    private final RateLimits limits;
    private final UserActivity activity;
    private final AgentHarness harness;
    private final Clock clock;

    public UsageApi(UserRepository users, UserSpendRepository spend, RateLimits limits, UserActivity activity,
                    AgentHarness harness, Clock clock) {
        this.users = users;
        this.spend = spend;
        this.limits = limits;
        this.activity = activity;
        this.harness = harness;
        this.clock = clock;
    }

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

    /** {@code GET /api/admin/usage?period=}: every user, the highest cost first. */
    public Map<String, Object> usage(String period) {
        Instant now = clock.instant();
        String key = keyOf(period, now);
        Map<String, UserSpendRepository.Spend> spent = spend.list(key);
        List<Map<String, Object>> rows = new ArrayList<>();
        double cost = 0;
        long runs = 0;
        long in = 0;
        long out = 0;
        long sandboxMs = 0;
        long hits = 0;
        for (User u : users.all()) {
            var s = spent.getOrDefault(u.id(), UserSpendRepository.Spend.ZERO);
            Map<String, Long> used = limits.usedOf(u.id());
            long tokensIn = 0;
            long tokensOut = 0;
            var chats = harness.sessions().list(u.id());
            for (ChatSessionData c : chats) {
                tokensIn += c.inputTokens();
                tokensOut += c.outputTokens();
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> h = limits.hitsOf(u.id());
            long total = ((Number) h.get("total")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.id());
            m.put("name", u.name());
            m.put("role", u.role());
            m.put("estimatedCostUsd", s.costUsd());
            m.put("unpricedTurns", s.unpricedTurns());
            m.put("inputTokens", tokensIn);
            m.put("outputTokens", tokensOut);
            m.put("chats", chats.size());
            m.put("runs", used.get("runs"));
            m.put("toolCalls", used.get("toolCalls"));
            m.put("requests", used.get("requests"));
            m.put("sandboxMinutes", Math.round(used.get("sandboxMillis") / 600.0) / 100.0);
            m.put("uploadBytes", used.get("uploadBytes"));
            m.put("limitHits", total);
            m.put("limitHitsByKey", h.get("byKey"));
            m.put("lastLimitHit", h.get("last"));
            m.put("lastSeen", activity.lastSeen(u.id()).map(Instant::toString).orElse(null));
            rows.add(m);
            cost += s.costUsd();
            runs += used.get("runs");
            in += tokensIn;
            out += tokensOut;
            sandboxMs += used.get("sandboxMillis");
            hits += total;
        }
        rows.sort(Comparator.comparingDouble((Map<String, Object> r) -> (Double) r.get("estimatedCostUsd")).reversed()
                .thenComparing(Comparator.comparingLong((Map<String, Object> r) -> (Long) r.get("runs")).reversed())
                .thenComparing(r -> (String) r.get("id")));
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("users", rows.size());
        totals.put("estimatedCostUsd", cost);
        totals.put("inputTokens", in);
        totals.put("outputTokens", out);
        totals.put("runs", runs);
        totals.put("sandboxMinutes", Math.round(sandboxMs / 600.0) / 100.0);
        totals.put("limitHits", hits);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("period", key);
        res.put("counters", "runs, toolCalls, requests, sandboxMinutes, uploadBytes, limitHits and lastSeen count since this node started; cost is the period; tokens are those of the chats the user still owns");
        res.put("totals", totals);
        res.put("users", rows);
        return res;
    }

    static final List<String> COLUMNS = List.of("id", "name", "role", "estimatedCostUsd", "unpricedTurns", "inputTokens",
            "outputTokens", "chats", "runs", "toolCalls", "requests", "sandboxMinutes", "uploadBytes", "limitHits", "lastSeen");

    /** {@code GET /api/admin/usage.csv?period=}: the same rows as CSV (RFC 4180; a cell that could run as a formula is prefixed). */
    @SuppressWarnings("unchecked")
    public String csv(String period) {
        Map<String, Object> data = usage(period);
        StringBuilder sb = new StringBuilder("period,").append(String.join(",", COLUMNS)).append("\r\n");
        for (Map<String, Object> r : (List<Map<String, Object>>) data.get("users")) {
            sb.append(cell(data.get("period")));
            for (String c : COLUMNS) sb.append(',').append(cell(r.get(c)));
            sb.append("\r\n");
        }
        return sb.toString();
    }

    static String cell(Object v) {
        String s = v == null ? "" : String.valueOf(v);
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 && !(v instanceof Number)) s = "'" + s;
        return s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0
                ? '"' + s.replace("\"", "\"\"") + '"' : s;
    }
}
