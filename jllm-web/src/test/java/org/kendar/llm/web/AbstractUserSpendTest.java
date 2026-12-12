package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.auth.BudgetGuard;
import org.kendar.llm.harness.identity.SpendingManager;
import org.kendar.llm.harness.identity.SpendingManager.Spend;
import org.kendar.llm.web.commons.admin.SpendApi;
import org.kendar.llm.web.commons.users.RoleBudgetGuard;
import org.kendar.llm.web.commons.users.UserBudgets;
import org.kendar.llm.web.spring.SpendController;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.web.WebauthFixture.MAPPER;
import static org.kendar.llm.web.WebauthFixture.json;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The spend ledger and the role budgets, held to the same checks on every store: the repository contract, then the
 * budget behavior (guard, APIs, deletion) over it. Subclasses give the store ({@link #open()}, called again to reopen
 * the same one).
 */
abstract class AbstractUserSpendTest {

    private static final String BUDGET = "/api/admin/roles/reader/settings/cost-budget";

    @TempDir
    Path dir;

    private final List<AutoCloseable> open = new ArrayList<>();
    WebauthFixture f;
    SpendingManager spend;
    final WebauthFixture.MutableClock clock = new WebauthFixture.MutableClock();
    RoleBudgetGuard guard;
    MockMvc mvc;
    Cookie admin;

    /** Opens the store (a new empty one the first time, the same one after); register what to close with {@link #closeLater}. */
    abstract SpendingManager open() throws Exception;

    final void closeLater(AutoCloseable c) {
        open.add(c);
    }

    /** Closes the stores so that {@link #open()} reads what was persisted. */
    final void closeAll() throws Exception {
        for (AutoCloseable c : open) c.close();
        open.clear();
    }

    @BeforeEach
    void start() throws Exception {
        f = new WebauthFixture(dir);
        clock.now = Instant.parse("2026-12-03T10:00:00Z");
        spend = open();
        var budgets = new UserBudgets(f.users, f.permissions);
        guard = new RoleBudgetGuard(budgets, spend, clock);
        f.lifecycle.register("spend", spend::deleteUser);
        mvc = f.mvcWith(List.of(new SpendController(new SpendApi(f.users, budgets, spend, f.harness, clock))));
        f.user("sam", "reader"); // a second user of the same role as rita
        admin = f.signIn("admin");
    }

    @AfterEach
    void stop() throws Exception {
        closeAll();
    }

    // ---- helpers

    private ResultActions call(Cookie c, String method, String path, Object body) throws Exception {
        var req = request(org.springframework.http.HttpMethod.valueOf(method), path).cookie(c)
                .contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(body == null ? Map.of() : body));
        return mvc.perform(req);
    }

    private void budget(Object value) throws Exception {
        call(admin, "PUT", BUDGET, value).andExpect(status().isOk());
    }

    private static Map<String, Object> budget(double limit, String period, int warn, String action) {
        return Map.of("limitUsd", limit, "period", period, "warnAtPercent", warn, "action", action);
    }

    // ---- the manager contract

    /** A check as the loop does it: begins a turn and, when admitted, gives it back. */
    private BudgetGuard.Verdict check(String user) {
        var a = guard.begin(user);
        guard.release(a);
        return a.verdict();
    }

    @Test
    void addsAccumulateAndAnUnknownEntryIsZero() {
        assertEquals(Spend.ZERO, spend.get("ann", "2026-12"));
        spend.add("ann", 1.5, 0);
        spend.add("ann", 0.25, 2);
        assertEquals(1.75, spend.get("ann", "2026-12").costUsd(), 1e-9);
        assertEquals(2, spend.get("ann", "2026-12").unpricedTurns());
        for (String key : List.of("2026-12-03", "2026-W49", "2026-12", "total")) {
            assertEquals(1.75, spend.get("ann", key).costUsd(), 1e-9, key);
        }
        assertEquals(Spend.ZERO, spend.get("ann", "2026-11"), "another period");
        assertEquals(Spend.ZERO, spend.get("bob", "2026-12"), "another user");
    }

    @Test
    void listResetAndDeleteUser() {
        spend.add("ann", 1, 0);
        spend.add("bob", 2, 1);
        clock.now = Instant.parse("2026-11-03T10:00:00Z");
        spend.add("bob", 9, 0);
        Map<String, Spend> december = spend.list("2026-12");
        assertEquals(java.util.Set.of("ann", "bob"), december.keySet());
        assertEquals(2, december.get("bob").costUsd(), 1e-9);

        spend.reset("bob", "2026-12");
        assertEquals(Spend.ZERO, spend.get("bob", "2026-12"));
        assertEquals(9, spend.get("bob", "2026-11").costUsd(), 1e-9, "only that period");
        spend.reset("bob", "2026-12"); // nothing to reset is fine
        spend.reset("nobody", "2026-12");

        spend.deleteUser("bob");
        assertEquals(Spend.ZERO, spend.get("bob", "2026-11"));
        assertEquals(java.util.Set.of("ann"), spend.list("2026-12").keySet());
        spend.deleteUser("bob");
    }

    @Test
    void spendSurvivesAReopen() throws Exception {
        spend.add("ann", 1.25, 3);
        closeAll();
        SpendingManager again = open();
        assertEquals(new Spend(1.25, 3), again.get("ann", "2026-12"));
        assertEquals(java.util.Set.of("ann"), again.list("2026-12").keySet());
    }

    @Test
    void concurrentAddsLoseNothing() throws Exception {
        int threads = 8;
        int each = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                done.add(pool.submit(() -> {
                    for (int i = 0; i < each; i++) spend.add("ann", 0.01, 1);
                }));
            }
            for (Future<?> d : done) d.get();
        } finally {
            pool.shutdownNow();
        }
        assertEquals(threads * each * 0.01, spend.get("ann", "2026-12").costUsd(), 1e-6);
        assertEquals(threads * each, spend.get("ann", "2026-12").unpricedTurns());
    }

    @Test
    void beginAdmitsOnlyTurnsThatStartBelowTheLimit() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<SpendingManager.Admission>> turns = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                turns.add(pool.submit(() -> {
                    go.await();
                    return spend.begin("ann", "2026-12", 1.0, 0.3);
                }));
            }
            go.countDown();
            int admitted = 0;
            for (var t : turns) {
                if (t.get().admitted()) admitted++;
            }
            // starts at 0, 0.3, 0.6 and 0.9 are below the limit of 1.0: one turn more is allowed
            assertEquals(4, admitted);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1.2, spend.get("ann", "2026-12").costUsd(), 1e-9);
        assertEquals(1.2, spend.get("ann", "total").costUsd(), 1e-9, "every period key");
    }

    @Test
    void aRefusedBeginReservesNothingAndReportsTheSpend() {
        spend.add("ann", 1.5, 2);
        var refused = spend.begin("ann", "2026-12", 1.5, 0.1);
        assertFalse(refused.admitted(), "at the limit");
        assertEquals(1.5, refused.usedUsd(), 1e-9);
        assertEquals(2, refused.unpricedTurns());
        assertEquals(1.5, spend.get("ann", "2026-12").costUsd(), 1e-9);
        assertEquals(1.5, spend.get("ann", "total").costUsd(), 1e-9);
        spend.settle(refused, 5, 1); // a refused turn has nothing to settle or release
        spend.release(refused);
        assertEquals(1.5, spend.get("ann", "2026-12").costUsd(), 1e-9);
    }

    @Test
    void anInfiniteLimitNeverRefuses() {
        for (int i = 0; i < 5; i++) {
            assertTrue(spend.begin("ann", "2026-12", Double.POSITIVE_INFINITY, 1).admitted());
        }
        assertEquals(5, spend.get("ann", "2026-12").costUsd(), 1e-9);
    }

    @Test
    void settleReplacesTheProvisionalAmountWhetherTheRealCostIsAboveOrBelow() {
        var above = spend.begin("ann", "2026-12", 10, 0.5);
        assertEquals(0.5, spend.get("ann", "2026-12").costUsd(), 1e-9, "provisional counted");
        spend.settle(above, 0.8, 1);
        for (String key : List.of("2026-12-03", "2026-W49", "2026-12", "total")) {
            assertEquals(new Spend(0.8, 1), spend.get("ann", key), key);
        }
        var below = spend.begin("ann", "2026-12", 10, 0.5);
        assertEquals(1.3, spend.get("ann", "2026-12").costUsd(), 1e-9);
        spend.settle(below, 0.2, 0);
        assertEquals(1.0, spend.get("ann", "2026-12").costUsd(), 1e-9);
        assertEquals(1, spend.get("ann", "total").unpricedTurns());
    }

    @Test
    void releaseRestoresTheSpend() {
        spend.add("ann", 1, 0);
        var turn = spend.begin("ann", "2026-12", 10, 0.5);
        assertEquals(1.5, spend.get("ann", "2026-12").costUsd(), 1e-9);
        spend.release(turn);
        for (String key : List.of("2026-12-03", "2026-W49", "2026-12", "total")) {
            assertEquals(1, spend.get("ann", key).costUsd(), 1e-9, key);
        }
    }

    @Test
    void aSettleAfterAResetDoesNotGoNegative() {
        var turn = spend.begin("ann", "2026-12", 10, 0.5);
        spend.reset("ann", "2026-12");
        spend.settle(turn, 0.2, 0);
        assertEquals(0.2, spend.get("ann", "2026-12").costUsd(), 1e-9);
        var other = spend.begin("bob", "2026-12", 10, 0.5);
        spend.reset("bob", "2026-12");
        spend.release(other);
        assertTrue(spend.get("bob", "2026-12").costUsd() >= 0);
    }

    @Test
    void aCrashBetweenBeginAndSettleLeavesTheProvisionalAmountCountedUntilAReset() throws Exception {
        spend.begin("ann", "2026-12", 10, 0.5); // never settled nor released
        closeAll();
        SpendingManager again = open();
        assertEquals(0.5, again.get("ann", "2026-12").costUsd(), 1e-9);
        assertEquals(0.5, again.get("ann", "total").costUsd(), 1e-9);
        again.reset("ann", "2026-12");
        assertEquals(Spend.ZERO, again.get("ann", "2026-12"));
    }

    // ---- the budget

    /** A ledger that can be made to fail on reads (begin included) and on settling. */
    private static final class Flaky implements SpendingManager {
        final SpendingManager in;
        volatile boolean failRead, failSettle;

        Flaky(SpendingManager in) {
            this.in = in;
        }

        public Admission begin(String u, String k, double limit, double provisional) {
            if (failRead) throw new IllegalStateException("ledger down");
            return in.begin(u, k, limit, provisional);
        }

        public void settle(Admission a, double actual, int n) {
            if (failSettle) throw new IllegalStateException("ledger down");
            in.settle(a, actual, n);
        }

        public void release(Admission a) {
            in.release(a);
        }

        public void add(String u, double c, int n) {
            in.add(u, c, n);
        }

        public Spend get(String u, String k) {
            if (failRead) throw new IllegalStateException("ledger down");
            return in.get(u, k);
        }

        public Map<String, Spend> list(String k) {
            return in.list(k);
        }

        public void reset(String u, String k) {
            in.reset(u, k);
        }

        public void deleteUser(String u) {
            in.deleteUser(u);
        }
    }

    private Flaky flaky() {
        Flaky fl = new Flaky(spend);
        guard = new RoleBudgetGuard(new UserBudgets(f.users, f.permissions), fl, clock);
        return fl;
    }

    @Test
    void aBlockBudgetFailsClosedWhenTheLedgerFailsAndAWarnBudgetFailsOpen() throws Exception {
        Flaky fl = flaky();
        budget(budget(1, "month", 80, "block"));
        fl.failRead = true;
        var v = check("rita");
        assertTrue(v.blocked());
        assertEquals("Budget cannot be verified right now", v.message());
        assertTrue(check("rita").blocked(), "every check, not only the first");
        fl.failRead = false;
        assertFalse(check("rita").blocked(), "back to normal when the ledger is back");

        budget(budget(1, "month", 80, "warn"));
        fl.failRead = true;
        assertEquals(BudgetGuard.Verdict.OK, check("rita"));
        assertEquals(BudgetGuard.Verdict.OK, check("gus"), "no budget");
    }

    @Test
    void aFailedSettleLeavesTheProvisionalAmountCounted() throws Exception {
        Flaky fl = flaky();
        budget(budget(10, "month", 80, "block"));
        var turn = guard.begin("rita");
        assertFalse(turn.blocked());
        fl.failSettle = true;
        guard.settle(turn, 1.5, 1); // the run is paid for; nothing throws
        assertEquals(0.1, spend.get("rita", "2026-12").costUsd(), 1e-9, "the provisional amount, 1% of the limit");
        fl.failSettle = false;
        guard.release(turn); // a later release gives it back
        assertEquals(0, spend.get("rita", "2026-12").costUsd(), 1e-9);
    }

    @Test
    void aTurnWithoutAReservationIsAddedWhenSettled() throws Exception {
        Flaky fl = flaky();
        budget(budget(10, "month", 80, "warn"));
        fl.failRead = true;
        var turn = guard.begin("rita"); // warn budget, ledger down: the turn goes on without a reservation
        assertFalse(turn.blocked());
        fl.failRead = false;
        guard.settle(turn, 0.5, 0);
        assertEquals(0.5, spend.get("rita", "2026-12").costUsd(), 1e-9);
    }

    @Test
    void parallelTurnsSeeEachOthersReservation() throws Exception {
        budget(budget(1, "month", 80, "block"));
        guard.add("rita", 0.995, 0);
        var first = guard.begin("rita");
        assertFalse(first.blocked(), "starts below the limit: one turn more is allowed");
        var second = guard.begin("rita");
        assertTrue(second.blocked(), "the first turn's reservation counts");
        assertEquals("Budget of $1 for this month used", second.message());
        guard.settle(first, 0.5, 0);
        assertEquals(1.495, spend.get("rita", "2026-12").costUsd(), 1e-9, "the real cost, above the limit");
    }

    @Test
    void settleReplacesTheReservationAndTheNextOneIsTheAverageTurn() throws Exception {
        budget(budget(100, "month", 80, "block"));
        var first = guard.begin("rita");
        assertEquals(1, spend.get("rita", "2026-12").costUsd(), 1e-9, "1% of the limit, the first time");
        guard.settle(first, 4, 0);
        assertEquals(4, spend.get("rita", "2026-12").costUsd(), 1e-9);
        var second = guard.begin("rita");
        assertEquals(8, spend.get("rita", "2026-12").costUsd(), 1e-9, "the average turn: $4");
        guard.release(second);
        assertEquals(4, spend.get("rita", "2026-12").costUsd(), 1e-9);
    }

    @Test
    void anUnpricedTurnIsChargedTheConfiguredAmount() throws Exception {
        budget(Map.of("limitUsd", 1, "action", "block", "unpricedTurnUsd", 0.4));
        guard.add("rita", 0, 2);
        assertEquals(0.8, spend.get("rita", "2026-12").costUsd(), 1e-9);
        assertEquals(2, spend.get("rita", "2026-12").unpricedTurns());
        assertFalse(check("rita").blocked());
        guard.add("rita", 0, 1);
        assertTrue(check("rita").blocked(), "pushed over the limit with costUsd 0");
        guard.add("gus", 0, 3); // no budget: nothing extra
        assertEquals(0, spend.get("gus", "2026-12").costUsd());
    }

    @Test
    void blockUnpricedRefusesTheTurnsAfterAnUnpricedOneWithAClearMessage() throws Exception {
        budget(Map.of("limitUsd", 100, "action", "block", "blockUnpriced", true));
        assertTrue(f.permissions.role("reader").orElseThrow().costBudget().blockUnpriced());
        assertFalse(check("rita").blocked(), "nothing unpriced yet");
        guard.add("rita", 0, 1);
        var v = check("rita");
        assertTrue(v.blocked());
        assertEquals("Budget of $100 for this month cannot be enforced: a model without pricing was used", v.message());
        assertFalse(check("sam").blocked(), "the colleague has no unpriced turn");
        spend.reset("rita", "2026-12");
        assertFalse(check("rita").blocked(), "an admin reset clears it");
    }

    @Test
    void blockUnpricedIsOffByDefaultAlsoForABlockBudget() throws Exception {
        budget(Map.of("limitUsd", 100, "action", "block"));
        assertFalse(f.permissions.role("reader").orElseThrow().costBudget().blockUnpriced());
        guard.add("rita", 0, 3);
        assertFalse(check("rita").blocked(), "unpriced turns are allowed as before");
        call(admin, "PUT", BUDGET, Map.of("limitUsd", 5, "blockUnpriced", "yes")).andExpect(status().isBadRequest());
    }

    @Test
    void theUnpricedAmountIsValidatedByTheAdminApi() throws Exception {
        budget(Map.of("limitUsd", 5, "unpricedTurnUsd", 0.25));
        assertEquals(0.25, f.permissions.role("reader").orElseThrow().costBudget().unpricedTurnUsd(), 1e-9);
        for (Object bad : List.<Object>of(Map.of("limitUsd", 5, "unpricedTurnUsd", -1),
                Map.of("limitUsd", 5, "unpricedTurnUsd", "x"))) {
            call(admin, "PUT", BUDGET, bad).andExpect(status().isBadRequest());
        }
        assertEquals(0.25, f.permissions.role("reader").orElseThrow().costBudget().unpricedTurnUsd(), 1e-9);
    }

    @Test
    void everyMemberOfARoleHasTheirOwnAllowance() throws Exception {
        budget(budget(1, "month", 80, "block"));
        guard.add("rita", 0.6, 0);
        assertEquals(BudgetGuard.Verdict.OK, check("rita"));
        guard.add("rita", 0.5, 0);

        BudgetGuard.Verdict v = check("rita");
        assertTrue(v.blocked());
        assertEquals("Budget of $1 for this month used", v.message());
        assertEquals(BudgetGuard.Verdict.OK, check("sam"), "a colleague's spend is not drawn on");
        guard.add("sam", 0.9, 0);
        assertTrue(check("rita").blocked());
        assertFalse(check("sam").blocked());
    }

    @Test
    void aBlockByTheBudgetIsReportedOncePerUserAndPeriod() throws Exception {
        List<String> blocked = new ArrayList<>();
        guard.onBlocked((user, message) -> blocked.add(user + ": " + message));
        budget(budget(1, "month", 80, "block"));
        guard.add("rita", 1.5, 0);
        assertTrue(check("rita").blocked());
        assertTrue(check("rita").blocked());
        assertTrue(check("rita").blocked(), "every check still blocks");
        assertEquals(List.of("rita: Budget of $1 for this month used"), blocked, "the report is once");
        guard.add("sam", 2, 0);
        assertTrue(check("sam").blocked());
        assertEquals(2, blocked.size());
        clock.now = Instant.parse("2027-01-03T10:00:00Z"); // next month: a new period, a new report
        guard.add("rita", 2, 0);
        assertTrue(check("rita").blocked());
        assertEquals(3, blocked.size());
        // a failing listener never changes the verdict
        guard.onBlocked((user, message) -> { throw new IllegalStateException("sink down"); });
        guard.add("gus", 0, 0);
        budget(budget(1, "month", 80, "block"));
        f.user("tim", "reader");
        guard.add("tim", 3, 0);
        assertTrue(check("tim").blocked());
    }

    @Test
    void aRoleWithoutBudgetAndAnUnknownOrAbsentUserAreNeverBlocked() throws Exception {
        budget(budget(1, "month", 80, "block"));
        guard.add("gus", 500, 0);
        assertEquals(BudgetGuard.Verdict.OK, check("gus"), "guest has no budget");
        assertEquals(BudgetGuard.Verdict.OK, check(null));
        assertEquals(BudgetGuard.Verdict.OK, check("nobody"));
        guard.add(null, 5, 0);
        assertEquals(500, spend.get("gus", "2026-12").costUsd(), 1e-9, "spend is recorded either way");
    }

    @Test
    void anAllowanceStartsAgainWithTheNextPeriod() throws Exception {
        budget(budget(1, "day", 80, "block"));
        guard.add("rita", 1, 0);
        assertTrue(check("rita").blocked());

        clock.now = clock.now.plus(Duration.ofDays(1)); // 2026-12-04
        assertEquals(BudgetGuard.Verdict.OK, check("rita"));
        assertEquals(1, spend.get("rita", "2026-12-03").costUsd(), 1e-9, "the day before is kept");
        guard.add("rita", 0.5, 0);
        assertEquals(1.5, spend.get("rita", "2026-12").costUsd(), 1e-9, "the month keeps adding up");
        assertEquals(1.5, spend.get("rita", "total").costUsd(), 1e-9);
        assertEquals(1.5, spend.get("rita", "2026-W49").costUsd(), 1e-9);

        clock.now = Instant.parse("2027-01-01T00:00:01Z"); // the week of 2027-01-01 is 2026-W53
        guard.add("rita", 0.25, 0);
        assertEquals(0.25, spend.get("rita", "2027-01-01").costUsd(), 1e-9);
        assertEquals(0.25, spend.get("rita", "2027-01").costUsd(), 1e-9);
        assertEquals(0.25, spend.get("rita", "2026-W53").costUsd(), 1e-9);
    }

    @Test
    void aPerUserLimitReplacesTheRolesOne() throws Exception {
        budget(budget(1, "month", 80, "block"));
        f.send(admin, "PUT", "/api/admin/users/rita/limits", Map.of("budgetUsd", 5)).andExpect(status().isOk());
        guard.add("rita", 2, 0);
        guard.add("sam", 2, 0);
        assertFalse(check("rita").blocked(), "raised to $5");
        assertTrue(check("sam").blocked(), "the role's $1");
        guard.add("rita", 3, 0);
        assertEquals("Budget of $5 for this month used", check("rita").message());

        JsonNode usage = json(call(f.signIn("rita"), "GET", "/api/me/usage", null).andExpect(status().isOk()));
        assertEquals(5, usage.path("limitUsd").asDouble(), 1e-9);
        assertTrue(usage.path("budget").path("personal").asBoolean());

        Map<String, Object> clear = new java.util.HashMap<>();
        clear.put("budgetUsd", null);
        f.send(admin, "PUT", "/api/admin/users/rita/limits", clear).andExpect(status().isOk());
        assertTrue(check("rita").blocked(), "back to the role's limit");
        f.send(admin, "PUT", "/api/admin/users/rita/limits", Map.of("budgetUsd", 0)).andExpect(status().isBadRequest());
        f.send(admin, "PUT", "/api/admin/users/rita/limits", Map.of("budgetUsd", -2)).andExpect(status().isBadRequest());
        f.send(admin, "PUT", "/api/admin/users/rita/limits", Map.of("budgetUsd", "5")).andExpect(status().isBadRequest());
    }

    @Test
    void theNoticeComesOnceAtTheWarnShareAndOnceAtTheLimit() throws Exception {
        budget(budget(10, "month", 50, "warn"));
        guard.add("rita", 4, 0);
        assertEquals(BudgetGuard.Verdict.OK, check("rita"));

        guard.add("rita", 1, 0); // 50%
        BudgetGuard.Verdict first = check("rita");
        assertFalse(first.blocked());
        assertNotNull(first.message());
        assertTrue(first.message().contains("50%"), first.message());
        assertEquals(BudgetGuard.Verdict.OK, check("rita"), "once");

        guard.add("rita", 6, 0); // over the limit: action warn never blocks
        BudgetGuard.Verdict limit = check("rita");
        assertFalse(limit.blocked());
        assertNotNull(limit.message());
        assertEquals(BudgetGuard.Verdict.OK, check("rita"), "once again");
        assertEquals(BudgetGuard.Verdict.OK, check("sam"), "the other member has none");
    }

    @Test
    void anAdminResetsASpendAndItIsAudited() throws Exception {
        budget(budget(1, "month", 80, "block"));
        guard.add("rita", 2, 0);
        assertTrue(check("rita").blocked());

        call(f.signIn("rita"), "POST", "/api/admin/users/rita/spend/reset", Map.of()).andExpect(status().isForbidden());
        assertEquals(2, spend.get("rita", "2026-12").costUsd(), 1e-9);

        JsonNode r = json(call(admin, "POST", "/api/admin/users/rita/spend/reset", Map.of()).andExpect(status().isOk()));
        assertEquals("2026-12", r.path("period").asText());
        assertEquals(2, r.path("previousUsd").asDouble(), 1e-9);
        assertEquals(Spend.ZERO, spend.get("rita", "2026-12"));
        assertFalse(check("rita").blocked());
        assertTrue(f.audit.contains("user.spend.reset admin rita"), f.audit.toString());
        assertEquals(2, spend.get("rita", "total").costUsd(), 1e-9, "only the period of the budget");

        call(admin, "POST", "/api/admin/users/nobody/spend/reset", Map.of()).andExpect(status().isNotFound());
        call(admin, "POST", "/api/admin/users/rita/spend/reset", Map.of("period", "decade")).andExpect(status().isBadRequest());
        call(admin, "POST", "/api/admin/users/rita/spend/reset", Map.of("period", "total")).andExpect(status().isOk());
        assertEquals(Spend.ZERO, spend.get("rita", "total"));
    }

    @Test
    void deletingAUserClearsTheirSpend() throws Exception {
        guard.add("rita", 1, 0);
        guard.add("sam", 2, 0);
        f.send(admin, "DELETE", "/api/admin/users/rita", null).andExpect(status().isNoContent());
        assertEquals(Spend.ZERO, spend.get("rita", "2026-12"));
        assertEquals(Spend.ZERO, spend.get("rita", "total"));
        assertEquals(java.util.Set.of("sam"), spend.list("2026-12").keySet());
    }

    @Test
    void theAdminTableListsEveryUserHighestSpendFirst() throws Exception {
        budget(budget(10, "month", 80, "block"));
        guard.add("rita", 2.5, 1);
        guard.add("sam", 7.5, 0);
        guard.add("gus", 9, 0);

        JsonNode t = json(call(admin, "GET", "/api/admin/spend?period=month", null).andExpect(status().isOk()));
        assertEquals("2026-12", t.path("period").asText());
        assertEquals(19, t.path("totalUsd").asDouble(), 1e-9);
        JsonNode rows = t.path("users");
        assertEquals(List.of("gus", "sam", "rita", "admin"),
                java.util.stream.StreamSupport.stream(rows.spliterator(), false).map(r -> r.path("id").asText()).toList());
        JsonNode sam = rows.get(1);
        assertEquals("reader", sam.path("role").asText());
        assertEquals(10, sam.path("limitUsd").asDouble(), 1e-9);
        assertEquals(75, sam.path("percentUsed").asDouble(), 1e-9);
        assertEquals(1, rows.get(2).path("unpricedTurns").asInt());
        assertTrue(rows.get(0).path("limitUsd").isNull(), "guest has no budget");

        // another period of the same table: the day, an explicit key, the limit only where the period matches
        JsonNode day = json(call(admin, "GET", "/api/admin/spend?period=day", null));
        assertEquals("2026-12-03", day.path("period").asText());
        assertTrue(day.path("users").get(1).path("limitUsd").isNull(), "the budget is a monthly one");
        JsonNode nov = json(call(admin, "GET", "/api/admin/spend?period=2026-11", null));
        assertEquals(0, nov.path("totalUsd").asDouble(), 1e-9);
        assertEquals(4, nov.path("users").size(), "users without spend are listed");
        assertEquals("2026-12", json(call(admin, "GET", "/api/admin/spend", null)).path("period").asText());

        call(admin, "GET", "/api/admin/spend?period=forever", null).andExpect(status().isBadRequest());
        call(f.signIn("rita"), "GET", "/api/admin/spend", null).andExpect(status().isForbidden());
    }

    @Test
    void aUserSeesTheirOwnSpendAgainstTheBudget() throws Exception {
        budget(budget(10, "week", 80, "block"));
        guard.add("rita", 8.5, 0);
        Cookie rita = f.signIn("rita");

        JsonNode u = json(call(rita, "GET", "/api/me/usage", null).andExpect(status().isOk()));
        assertEquals("week", u.path("period").asText());
        assertEquals("2026-W49", u.path("periodKey").asText());
        assertEquals("2026-12-07T00:00:00Z", u.path("periodEnd").asText());
        assertEquals(8.5, u.path("spendUsd").asDouble(), 1e-9);
        assertEquals(10, u.path("limitUsd").asDouble(), 1e-9);
        assertEquals(1.5, u.path("remainingUsd").asDouble(), 1e-9);
        assertEquals(85, u.path("percentUsed").asDouble(), 1e-9);
        assertFalse(u.path("blocked").asBoolean());
        assertEquals("block", u.path("budget").path("action").asText());

        guard.add("rita", 2, 0);
        assertTrue(json(call(rita, "GET", "/api/me/usage", null)).path("blocked").asBoolean());
        assertEquals(0, json(call(rita, "GET", "/api/me/usage", null)).path("remainingUsd").asDouble(), 1e-9);

        JsonNode gus = json(call(f.signIn("gus"), "GET", "/api/me/usage", null).andExpect(status().isOk()));
        assertTrue(gus.path("budget").isNull());
        assertTrue(gus.path("limitUsd").isNull());
        assertEquals("month", gus.path("period").asText());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/me/usage"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void anInvalidBudgetIsRefusedWithA400AndChangesNothing() throws Exception {
        budget(budget(5, "month", 80, "block"));
        for (Object bad : List.<Object>of(
                Map.of("limitUsd", 0), Map.of("limitUsd", -3), Map.of("limitUsd", "ten"), Map.of("period", "month"),
                Map.of("limitUsd", 5, "period", "year"), Map.of("limitUsd", 5, "action", "stop"),
                Map.of("limitUsd", 5, "warnAtPercent", 0), Map.of("limitUsd", 5, "warnAtPercent", 101),
                Map.of("limitUsd", 5, "warnAtPercent", 2.5), Map.of("limitUsd", 5, "bogus", 1), List.of(5), "5")) {
            call(admin, "PUT", BUDGET, bad).andExpect(status().isBadRequest());
        }
        assertEquals(5, f.permissions.role("reader").orElseThrow().costBudget().limitUsd(), 1e-9);

        // through the whole role save too
        call(admin, "PUT", "/api/admin/roles/reader", Map.of("tools", List.of("grep"),
                "settings", Map.of("cost-budget", Map.of("limitUsd", -1)))).andExpect(status().isBadRequest());
        assertEquals(5, f.permissions.role("reader").orElseThrow().costBudget().limitUsd(), 1e-9);

        // a short value is stored whole, with the defaults
        budget(Map.of("limitUsd", 7));
        var b = f.permissions.role("reader").orElseThrow().costBudget();
        assertEquals(7, b.limitUsd(), 1e-9);
        assertEquals("month", b.period().json());
        assertEquals(80, b.warnAtPercent());
        assertEquals("block", b.action().json());

        call(admin, "DELETE", BUDGET, null).andExpect(status().isOk());
        assertNull(f.permissions.role("reader").orElseThrow().costBudget());
        assertEquals(BudgetGuard.Verdict.OK, check("rita"));
    }
}
