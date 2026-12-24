package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.kendar.llm.js.CallDecision;
import org.kendar.llm.js.JsResult;
import org.kendar.llm.js.ScriptRequest;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** The container engine against a fake runner: no Docker, no process. */
class ContainerScriptEngineTest {

    private static final String OK_JSON = "\"fine\"";

    private static ContainerScriptEngine engine(FakeRunner runner) {
        return new ContainerScriptEngine(Fixtures.settings(300, 200, 4), Fixtures.fast(), runner);
    }

    private static Fixtures.Run run(String... allowed) {
        return new Fixtures.Run(Set.of(allowed), 50, (tool, args) -> "ok:" + tool + args);
    }

    private static JsResult go(ContainerScriptEngine e, Fixtures.Run run, int timeout, String... tools) {
        try (e) {
            return e.run(run.request("code", timeout, Fixtures.tools(tools)));
        }
    }

    // ── forged and untrusted ─────────────────────────────────────────────────

    @Test
    void startMessageCarriesTheProtocolVersionTokenToolsAndLimits() {
        FakeRunner f = new FakeRunner(r -> r.done(true, OK_JSON, "", null));
        JsResult res = go(engine(f), run("a"), 7, "a", "b");
        assertTrue(res.ok(), res.toString());
        JsonNode s = f.runners.get(0).start;
        assertEquals(1, s.path("v").asInt());
        assertEquals("start", s.path("type").asText());
        assertTrue(s.path("run").asText().matches("[A-Za-z0-9_-]{8,64}"));
        assertEquals(43, s.path("token").asText().length());
        assertEquals("chat-1", s.path("chat").asText());
        assertEquals(7000, s.path("limits").path("timeoutMs").asLong());
        assertEquals(1, s.path("tools").size(), "only the policy's allow list is exposed");
        assertEquals("a", s.path("tools").get(0).path("name").asText());
    }

    @Test
    void theLimitsOfTheRequestWinOverThoseTheEngineWasOpenedWith() throws Exception {
        FakeRunner f = new FakeRunner(r -> r.done(true, OK_JSON, "", null));
        var limits = org.kendar.llm.js.JsSettings.from(Wire.MAPPER.readTree("{\"maxTimeoutSeconds\":3,\"maxWallSeconds\":4,"
                + "\"statementLimit\":5,\"maxInnerCalls\":6,\"maxStackFrames\":7,\"maxAstDepth\":8,\"maxHeapMemory\":9}"));
        try (ContainerScriptEngine e = engine(f)) {
            assertTrue(e.run(run("a").request("code", 60, Fixtures.tools("a")).withLimits(limits)).ok());
        }
        JsonNode l = f.runners.get(0).start.path("limits");
        assertEquals(3000, l.path("timeoutMs").asLong());
        assertEquals(4000, l.path("wallMs").asLong());
        assertEquals(5, l.path("statementLimit").asLong());
        assertEquals(6, l.path("maxCalls").asInt());
        assertEquals(7, l.path("maxStackFrames").asInt());
        assertEquals(1000, l.path("maxAstDepth").asInt(), "that of the start, as the memory");
        assertEquals(256L << 20, l.path("heapBytes").asLong());
    }

    @Test
    void unknownToolGoesThroughThePolicyAndIsRefusedWithoutEndingTheRun() {
        FakeRunner f = new FakeRunner(r -> {
            JsonNode refused = r.call(1, "bash", "{}");
            assertFalse(refused.path("ok").asBoolean());
            assertEquals("refused", refused.path("code").asText());
            assertTrue(r.call(2, "a", "{}").path("ok").asBoolean());
            r.done(true, OK_JSON, "", null);
        });
        Fixtures.Run run = run("a");
        JsResult res = go(engine(f), run, 30, "a");
        assertTrue(res.ok(), res.toString());
        assertEquals(List.of(CallDecision.NOT_ALLOWED, CallDecision.ALLOWED), run.decisions());
        assertEquals(1, run.executed.get());
        assertTrue(f.kills.isEmpty());
    }

    @Test
    void outOfSequenceCallIsForgedAndKillsTheRunWithoutExecuting() {
        FakeRunner f = new FakeRunner(r -> {
            JsonNode res = r.call(3, "a", "{}");
            assertEquals("sequence", res.path("code").asText());
            Thread.sleep(5_000);
        });
        Fixtures.Run run = run("a");
        JsResult res = go(engine(f), run, 30, "a");
        assertFalse(res.ok());
        assertTrue(res.error().contains("forged"), res.error());
        assertEquals(List.of(CallDecision.FORGED), run.decisions());
        assertEquals(0, run.executed.get());
        assertEquals(1, f.kills.size(), "the daemon was asked to kill the run");
    }

    @Test
    void wrongTokenIsForgedAndNeverReachesThePolicy() {
        FakeRunner f = new FakeRunner(r -> {
            ObjectNode c = r.msg("call");
            c.put("token", "not-the-token");
            c.put("n", 1);
            c.put("tool", "a");
            c.putObject("args");
            r.send(c);
            Thread.sleep(5_000);
        });
        Fixtures.Run run = run("a");
        JsResult res = go(engine(f), run, 30, "a");
        assertFalse(res.ok());
        assertTrue(run.audit.isEmpty());
        assertEquals(0, run.executed.get());
        assertEquals(1, f.kills.size());
    }

    @Test
    void wrongRunIdAndWrongVersionAndGarbageEndTheRun() {
        for (String bad : new String[]{
                "{\"v\":1,\"type\":\"call\",\"run\":\"other\",\"token\":\"%T\",\"n\":1,\"tool\":\"a\",\"args\":{}}",
                "{\"v\":2,\"type\":\"heartbeat\",\"run\":\"%R\",\"token\":\"%T\"}",
                "not json at all",
                "[1,2,3]",
                "{\"v\":1,\"type\":\"nonsense\",\"run\":\"%R\",\"token\":\"%T\"}",
                "{\"v\":1,\"type\":\"call\",\"run\":\"%R\",\"token\":\"%T\",\"n\":1,\"tool\":\"a\",\"args\":\"{}\"}"}) {
            FakeRunner f = new FakeRunner(r -> {
                r.sendRaw(bad.replace("%T", r.token).replace("%R", r.run));
                Thread.sleep(5_000);
            });
            Fixtures.Run run = run("a");
            JsResult res = go(engine(f), run, 30, "a");
            assertFalse(res.ok(), bad);
            assertEquals(0, run.executed.get(), bad);
            assertEquals(1, f.kills.size(), bad);
        }
    }

    @Test
    void secondCallWhileOneIsPendingIsForged() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        FakeRunner f = new FakeRunner(r -> {
            ObjectNode c = r.msg("call");
            c.put("n", 1);
            c.put("tool", "a");
            c.putObject("args");
            r.send(c);
            c.put("n", 2);
            r.send(c);
            Thread.sleep(5_000);
        });
        Fixtures.Run run = new Fixtures.Run(Set.of("a"), 50, (t, a) -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
            return "late";
        });
        JsResult res = go(engine(f), run, 30, "a");
        release.countDown();
        assertFalse(res.ok());
        assertTrue(res.error().contains("second call"), res.error());
        assertEquals(1, f.kills.size());
    }

    @Test
    void redeliveryWithDifferentArgumentsIsForgedAndExecutesNothingMore() {
        FakeRunner f = new FakeRunner(r -> {
            assertTrue(r.call(1, "a", "{\"x\":1}").path("ok").asBoolean());
            JsonNode again = r.call(1, "a", "{\"x\":2}");
            assertFalse(again.path("ok").asBoolean());
            Thread.sleep(5_000);
        });
        Fixtures.Run run = run("a");
        JsResult res = go(engine(f), run, 30, "a");
        assertFalse(res.ok());
        assertEquals(1, run.executed.get());
        assertEquals(List.of(CallDecision.ALLOWED, CallDecision.FORGED), run.decisions());
    }

    // ── clocks and kill ──────────────────────────────────────────────────────

    @Test
    void runawayScriptIsKilledByTheServerClockAndTheDaemon() {
        FakeRunner f = new FakeRunner(r -> {
            while (true) {
                r.heartbeat();
                Thread.sleep(10);
            }
        });
        long t0 = System.nanoTime();
        JsResult res = go(engine(f), run("a"), 1, "a");
        assertFalse(res.ok());
        assertTrue(res.error().startsWith("Timeout"), res.error());
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0) < 5);
        assertEquals(1, f.kills.size());
        assertEquals(f.runners.get(0).run, f.kills.get(0), "killed by run id");
        assertEquals(0, f.restarts.get());
    }

    @Test
    void wallClockCountsToolTimeAndStopsTheToolCall() {
        AtomicBoolean interrupted = new AtomicBoolean();
        FakeRunner f = new FakeRunner(r -> r.call(1, "a", "{}"));
        Fixtures.Run run = new Fixtures.Run(Set.of("a"), 50, (t, a) -> {
            try {
                Thread.sleep(20_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw new IllegalStateException("stopped");
            }
            return "";
        });
        ContainerScriptEngine e = new ContainerScriptEngine(Fixtures.settings(1, 200, 4), Fixtures.fast(), f);
        JsResult res = go(e, run, 30, "a");
        assertFalse(res.ok());
        assertTrue(res.error().contains("in total"), res.error());
        assertEquals(1, f.kills.size());
    }

    @Test
    void killedRunnerWithoutResultFailsTheRun() {
        FakeRunner f = new FakeRunner(r -> {
            r.call(1, "a", "{}");
            // the process dies here: no done
        });
        JsResult res = go(engine(f), run("a"), 30, "a");
        assertFalse(res.ok());
        assertTrue(res.error().contains("exited without a result"), res.error());
    }

    @Test
    void hungRunnerIsGivenUpAfterTwiceTheSilenceTimeout() {
        FakeRunner f = new FakeRunner(r -> {
            r.heartbeat();
            Thread.sleep(30_000);
        });
        JsResult res = go(engine(f), run("a"), 30, "a");
        assertFalse(res.ok());
        assertTrue(res.error().contains("stopped answering"), res.error());
        assertEquals(1, f.kills.size());
    }

    @Test
    void daemonThatDoesNotAnswerKillGetsTheContainerRestarted() {
        FakeRunner f = new FakeRunner(r -> {
            while (true) {
                r.heartbeat();
                Thread.sleep(10);
            }
        });
        f.killWorks = false;
        JsResult res = go(engine(f), run("a"), 1, "a");
        assertFalse(res.ok());
        assertEquals(1, f.restarts.get());
    }

    @Test
    void runnerThatNeverStartsIsKilledAtTheStartTimeout() {
        FakeRunner f = new FakeRunner(r -> Thread.sleep(30_000));
        ContainerScriptEngine e = new ContainerScriptEngine(Fixtures.settings(300, 200, 4),
                new Tuning(50, 5_000, 200, 200, 4 << 20, 51200, 1 << 20, 1 << 20, 262144, 1 << 20, 1000, 5000, 1000), f);
        JsResult res = go(e, run("a"), 30, "a");
        assertFalse(res.ok());
        assertTrue(res.error().contains("did not start"), res.error());
    }

    @Test
    void userStopWithGraceLetsTheRunnerAnswerThenForcesIt() {
        AtomicBoolean stop = new AtomicBoolean();
        FakeRunner polite = new FakeRunner(r -> {
            stop.set(true);
            JsonNode k = r.next(5_000);
            assertEquals("cancel", k.path("reason").asText());
            assertTrue(k.path("graceMs").asLong() > 0);
            r.done(false, null, "partial", "Cancelled");
        });
        ScriptRequest req = new ScriptRequest("run", "chat-1", "code", 30, Fixtures.tools("a"), run("a").policy,
                stop::get, null, null);
        JsResult res;
        try (ContainerScriptEngine e = engine(polite)) {
            res = e.run(req);
        }
        assertFalse(res.ok());
        assertEquals("Cancelled by the user", res.error());
        assertEquals("partial", res.console());
        assertTrue(polite.kills.isEmpty(), "no forced kill when the runner answered");

        FakeRunner stubborn = new FakeRunner(r -> {
            while (true) {
                r.heartbeat();
                Thread.sleep(10);
            }
        });
        long t0 = System.nanoTime();
        try (ContainerScriptEngine e = engine(stubborn)) {
            res = e.run(new ScriptRequest("run", "chat-1", "code", 30, Fixtures.tools("a"), run("a").policy,
                    () -> true, null, null));
        }
        assertFalse(res.ok());
        assertEquals("Cancelled by the user", res.error());
        assertEquals(1, stubborn.kills.size());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) >= 900, "waited the 1 s grace period");
    }

    @Test
    void killNowDoesNotWaitForGrace() {
        FakeRunner f = new FakeRunner(r -> Thread.sleep(30_000));
        long t0 = System.nanoTime();
        JsResult res;
        try (ContainerScriptEngine e = engine(f)) {
            res = e.run(new ScriptRequest("run", "chat-1", "code", 30, Fixtures.tools("a"), run("a").policy,
                    () -> true, () -> true, null));
        }
        assertFalse(res.ok());
        assertEquals(1, f.kills.size());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 900);
    }

    // ── approval wait, idempotency ───────────────────────────────────────────

    @Test
    void approvalWaitLongerThanTheIdleTimeoutSurvivesOnHeartbeats() {
        FakeRunner f = new FakeRunner(r -> {
            JsonNode res = r.call(1, "a", "{}", 100, 10_000);
            r.done(true, "\"" + res.path("value").asText() + "\"", "", null);
        });
        f.silenceMs = 400; // the runner's dead-man switch, as in the real runner
        Fixtures.Run run = new Fixtures.Run(Set.of("a"), 50, (t, a) -> {
            try {
                Thread.sleep(1_500); // a human decides: well over 400 ms of silence from the tool
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return "approved";
        });
        JsResult res = go(engine(f), run, 1, "a"); // 1 s of script time: paused while the call is pending
        assertTrue(res.ok(), res.toString());
        assertEquals("\"approved\"", res.value());
        FakeRunner.Runner r = f.runners.get(0);
        assertFalse(r.silenceExit, "the runner heard the server all along");
        assertTrue(r.heartbeats.get() >= 10, "heartbeats: " + r.heartbeats.get());
        assertEquals(1, run.executed.get(), "redeliveries while pending did not execute again");
    }

    @Test
    void lostResultsAreAnsweredFromTheCacheAndTheToolRunsOnce() {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        FakeRunner f = new FakeRunner(r -> {
            seen.add(r.call(1, "a", "{\"p\":\"x\"}").path("value").asText());
            for (int i = 0; i < 3; i++) { // the result was lost on the way: the call is redelivered
                seen.add(r.call(1, "a", "{\"p\":\"x\"}").path("value").asText());
            }
            r.done(true, OK_JSON, "", null);
        });
        Fixtures.Run run = run("a");
        JsResult res = go(engine(f), run, 30, "a");
        assertTrue(res.ok(), res.toString());
        assertEquals(1, run.executed.get(), "no double write");
        assertEquals(List.of(CallDecision.ALLOWED, CallDecision.REPLAYED, CallDecision.REPLAYED, CallDecision.REPLAYED),
                run.decisions());
        assertEquals(1, new java.util.HashSet<>(seen).size(), seen.toString());
    }

    // ── floods ───────────────────────────────────────────────────────────────

    @Test
    void consoleFloodInDoneIsCappedAndSanitized() {
        String junk = "line\u001b[31m red\u0007\n".repeat(400_000);
        FakeRunner f = new FakeRunner(r -> r.done(true, OK_JSON, junk, null));
        JsResult res = go(engine(f), run("a"), 30, "a");
        assertTrue(res.ok());
        assertTrue(res.console().length() <= 50 * 1024);
        assertTrue(res.truncated());
        assertFalse(res.console().contains("\u001b") || res.console().contains("\u0007"));
    }

    @Test
    void hugeReturnedValueIsRefused() {
        FakeRunner f = new FakeRunner(r -> r.done(true, "x".repeat(2 << 20), "", null));
        JsResult res = go(engine(f), run("a"), 30, "a");
        assertFalse(res.ok());
        assertTrue(res.error().contains("too large"), res.error());
        assertNull(res.value());
    }

    @Test
    void hugeToolResultIsTruncatedBeforeItReachesTheRunner() {
        FakeRunner f = new FakeRunner(r -> {
            JsonNode res = r.call(1, "a", "{}");
            r.done(true, "\"" + res.path("value").asText().length() + ":" + res.path("truncated").asBoolean() + "\"",
                    "", null);
        });
        Fixtures.Run run = new Fixtures.Run(Set.of("a"), 50, (t, a) -> "\u0001".repeat(3_000_000));
        JsResult res = go(engine(f), run, 30, "a");
        assertTrue(res.ok(), res.toString());
        String[] parts = res.value().replace("\"", "").split(":");
        assertTrue(Integer.parseInt(parts[0]) <= 1 << 20, res.value());
        assertEquals("true", parts[1]);
    }

    @Test
    void oversizedLineFromTheRunnerEndsTheRun() {
        FakeRunner f = new FakeRunner(r -> {
            r.sendFrame(RunnerChannel.Frame.OVERSIZED);
            Thread.sleep(5_000);
        });
        JsResult res = go(engine(f), run("a"), 30, "a");
        assertFalse(res.ok());
        assertTrue(res.error().contains("too large"), res.error());
        assertEquals(1, f.kills.size());
    }

    @Test
    void oversizedArgumentsEndTheRunWithoutExecuting() {
        FakeRunner f = new FakeRunner(r -> {
            ObjectNode c = r.msg("call");
            c.put("n", 1);
            c.put("tool", "a");
            c.putObject("args").put("big", "x".repeat((1 << 20) + 10));
            r.send(c);
            Thread.sleep(5_000);
        });
        Fixtures.Run run = run("a");
        JsResult res = go(engine(f), run, 30, "a");
        assertFalse(res.ok());
        assertEquals(0, run.executed.get());
    }

    @Test
    void redeliveryFloodIsStopped() {
        FakeRunner f = new FakeRunner(r -> {
            r.call(1, "a", "{}");
            for (int i = 0; i < 5_000; i++) {
                ObjectNode c = r.msg("call");
                c.put("n", 1);
                c.put("tool", "a");
                c.putObject("args");
                r.send(c);
            }
            Thread.sleep(5_000);
        });
        Fixtures.Run run = run("a");
        JsResult res = go(engine(f), run, 30, "a");
        assertFalse(res.ok());
        assertEquals(1, run.executed.get());
    }

    // ── fail closed ──────────────────────────────────────────────────────────

    @Test
    void containerUnavailableFailsClosedAndNothingRuns() {
        FakeRunner f = new FakeRunner(r -> fail("must not start"));
        f.openFailure = new IOException("Cannot connect to the Docker daemon");
        Fixtures.Run run = run("a");
        JsResult res = go(engine(f), run, 30, "a");
        assertFalse(res.ok());
        assertTrue(res.error().contains("Cannot connect to the Docker daemon"), res.error());
        assertTrue(res.error().contains("does not fall back"), res.error());
        assertEquals(0, run.executed.get());
        assertTrue(run.audit.isEmpty());
    }

    @Test
    void launcherThatThrowsUnexpectedlyAlsoFailsClosed() {
        RunnerLauncher bad = new RunnerLauncher() {
            @Override
            public RunnerChannel open(String chatId, String runId, int max) {
                throw new IllegalStateException("registry exploded");
            }

            @Override
            public boolean kill(String chatId, String runId, java.time.Duration wait) {
                return false;
            }

            @Override
            public void restartContainer(String chatId, String runId) {
            }
        };
        try (ContainerScriptEngine e = new ContainerScriptEngine(Fixtures.settings(300, 200, 4), Fixtures.fast(), bad)) {
            JsResult res = e.run(run("a").request("code", 30, Fixtures.tools("a")));
            assertFalse(res.ok());
            assertTrue(res.error().contains("registry exploded"));
        }
    }

    // ── concurrency ──────────────────────────────────────────────────────────

    @Test
    void concurrentRunsDoNotMixTheirCallsOrResults() throws Exception {
        FakeRunner f = new FakeRunner(r -> {
            String id = r.start.path("code").asText();
            String last = "";
            for (int n = 1; n <= 3; n++) {
                last = r.call(n, "a", "{\"id\":\"" + id + "\",\"n\":" + n + "}").path("value").asText();
            }
            r.done(true, "\"" + last + "\"", "", null);
        });
        ContainerScriptEngine e = new ContainerScriptEngine(Fixtures.settings(300, 200, 3), Fixtures.fast(), f);
        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            List<Future<JsResult>> futures = new ArrayList<>();
            List<Fixtures.Run> runs = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                Fixtures.Run run = run("a");
                runs.add(run);
                String code = "script-" + i;
                futures.add(pool.submit(() -> e.run(run.request(code, 30, Fixtures.tools("a")))));
            }
            for (int i = 0; i < 12; i++) {
                JsResult res = futures.get(i).get(60, TimeUnit.SECONDS);
                assertTrue(res.ok(), res.toString());
                assertTrue(res.value().contains("\"script-" + i + "\""), res.value());
                assertEquals(3, runs.get(i).executed.get());
            }
            assertEquals(12, f.runners.stream().map(r -> r.run).distinct().count(), "a run id per run");
            assertEquals(12, f.runners.stream().map(r -> r.token).distinct().count(), "a token per run");
        } finally {
            pool.shutdownNow();
            e.close();
        }
    }
}
