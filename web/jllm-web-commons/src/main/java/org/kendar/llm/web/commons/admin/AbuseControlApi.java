package org.kendar.llm.web.commons.admin;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserLifecycle;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.identity.UserSpendRepository;
import org.kendar.llm.web.commons.Api;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.DisabledUsers;
import org.kendar.llm.web.commons.RunsSwitch;
import org.kendar.llm.web.commons.UserActivity;
import org.kendar.llm.web.commons.limits.RateLimits;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The fast response tools of an administrator (admin gate on every path):
 * <ul>
 *   <li>the global kill switch {@link RunsSwitch}: {@link #runs}, {@link #setRuns};</li>
 *   <li>the one-shot disable of a user ({@link #disableUser}): blocks the sign-in and the existing sessions, kills the
 *       runs and stops the sandbox containers at once, through the {@link UserLifecycle#revoke} steps (the same
 *       REVOKE-phase steps a delete runs first); the data stays, {@link #enableUser} undoes it;</li>
 *   <li>the list of users by activity ({@link #activeUsers}): runs now, last seen, limit hits, spend.</li>
 * </ul>
 * Each change is an audit event ({@code runs.disable}, {@code runs.enable}, {@code user.disable}, {@code user.enable}).
 */
public class AbuseControlApi {

    private static final int MAX_TEXT = 500;

    private final UserRepository users;
    private final UserLifecycle lifecycle;
    private final AgentHarness harness;
    private final RunsSwitch runs;
    private final DisabledUsers disabled;
    private final UserActivity activity;
    private final RateLimits limits;
    private final UserSpendRepository spend;
    private final Clock clock;

    public AbuseControlApi(UserRepository users, UserLifecycle lifecycle, AgentHarness harness, RunsSwitch runs,
                           DisabledUsers disabled, UserActivity activity, RateLimits limits, UserSpendRepository spend,
                           Clock clock) {
        this.users = users;
        this.lifecycle = lifecycle;
        this.harness = harness;
        this.runs = runs;
        this.disabled = disabled;
        this.activity = activity;
        this.limits = limits;
        this.spend = spend;
        this.clock = clock;
        // a deleted user takes the flag, the last-seen time and the hit counters with them
        lifecycle.register("disabled-flag", UserLifecycle.Phase.ACCOUNT, id -> {
            disabled.enable(id);
            activity.forget(id);
        });
    }

    private void audit(String action, String target, String detail) {
        AdminAudit.emit(harness, AdminAudit.actor(), action, target, detail);
    }

    private static String text(Map<String, Object> body, String key) {
        String v = body == null ? null : Api.text(body, key);
        if (v != null && v.length() > MAX_TEXT) throw new ApiException(400, key + " is longer than " + MAX_TEXT + " characters");
        return v == null || v.isBlank() ? null : v.strip();
    }

    // ---- the kill switch

    /** {@code GET /api/admin/runs}: {@code {disabled, message, since, by}}. */
    public Map<String, Object> runs() {
        return runs.json();
    }

    /** {@code PUT /api/admin/runs}: {@code {disabled: true|false, message}}. Runs in progress are not cancelled. */
    public Map<String, Object> setRuns(Map<String, Object> body) {
        Object d = body == null ? null : body.get("disabled");
        if (!(d instanceof Boolean off)) throw new ApiException(400, "disabled must be true or false");
        String message = text(body, "message");
        if (off) {
            runs.disable(message, AdminAudit.actor());
            audit("runs.disable", "runs", message == null ? "no message" : message);
        } else {
            runs.enable();
            audit("runs.enable", "runs", "runs enabled again");
        }
        return runs.json();
    }

    // ---- disable a user

    /**
     * {@code POST /api/admin/users/{id}/disable}: {@code {reason}}. Sets the flag first (so nothing new gets in), then
     * revokes: sessions out, runs killed, containers stopped. A failing step is reported in {@code steps} and
     * {@code complete=false}; calling it again retries (the steps are idempotent).
     */
    public Map<String, Object> disableUser(String id, Map<String, Object> body, Principal me) {
        User target = users.find(id).orElseThrow(() -> new ApiException(404, "Unknown user " + id));
        if (me != null && me.id().equals(id)) throw new ApiException(409, "You cannot disable your own account");
        if (target.admin() && users.all().stream().filter(u -> u.admin() && !u.id().equals(id) && !disabled.isDisabled(u.id())).count() == 0) {
            throw new ApiException(409, "The last enabled admin cannot be disabled");
        }
        String reason = text(body, "reason");
        disabled.disable(id, AdminAudit.actor(), reason);
        var result = lifecycle.revoke(id);
        audit("user.disable", id, (reason == null ? "no reason" : reason) + "; " + result.summary());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("disabled", true);
        out.put("complete", result.complete());
        out.put("steps", result.summary());
        return out;
    }

    /** {@code POST /api/admin/users/{id}/enable}: the user can sign in again; nothing that was stopped is restarted. */
    public Map<String, Object> enableUser(String id) {
        if (users.find(id).isEmpty()) throw new ApiException(404, "Unknown user " + id);
        boolean was = disabled.isDisabled(id);
        disabled.enable(id);
        if (was) audit("user.enable", id, "sign-in allowed again");
        return Map.of("id", id, "disabled", false, "wasDisabled", was);
    }

    // ---- who is active

    /**
     * {@code GET /api/admin/active-users}: every user, the busiest first (runs now, then last seen), at most
     * {@code limit} (default 100): {@code runs} now, {@code lastSeen} (this node, since it started), {@code limitHits}
     * (total, last, by key; since this node started), {@code spendDayUsd}, {@code spendMonthUsd}, {@code disabled}.
     */
    public Map<String, Object> activeUsers(Integer limit) {
        int max = limit == null || limit <= 0 ? 100 : Math.min(limit, 1000);
        Instant now = clock.instant();
        String day = CostBudget.Period.DAY.key(now);
        String month = CostBudget.Period.MONTH.key(now);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (User u : users.all()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.id());
            m.put("name", u.name());
            m.put("role", u.role());
            m.put("runs", limits.running(u.id()));
            m.put("lastSeen", activity.lastSeen(u.id()).map(Instant::toString).orElse(null));
            m.put("limitHits", limits.hitsOf(u.id()));
            m.put("spendDayUsd", spend.get(u.id(), day).costUsd());
            m.put("spendMonthUsd", spend.get(u.id(), month).costUsd());
            var d = disabled.get(u.id());
            m.put("disabled", d.isPresent());
            d.ifPresent(e -> {
                m.put("disabledSince", e.since() == null ? null : e.since().toString());
                m.put("disabledBy", e.by());
                m.put("disabledReason", e.reason());
            });
            rows.add(m);
        }
        rows.sort(Comparator.<Map<String, Object>>comparingInt(r -> -(Integer) r.get("runs"))
                .thenComparing(r -> r.get("lastSeen") == null ? "" : (String) r.get("lastSeen"), Comparator.reverseOrder())
                .thenComparing(r -> (String) r.get("id")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", rows.size());
        out.put("users", rows.size() > max ? rows.subList(0, max) : rows);
        out.put("periods", Map.of("day", day, "month", month));
        return out;
    }
}
