package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FlowEngineTest {

    private static JsonNode j(String s) {
        return Json.parse(s.replace('\'', '"'));
    }

    private static FlowDef flow(String s) {
        return FlowDef.parse(s.replace('\'', '"'));
    }

    // ---- phase 1: task with Java action around it, enforced shape

    private static final String TASK_FLOW = """
            {'name':'t','start':'a',
             'tasks':{'classify':{'agent':'ag','prompt':'Customer {{steps.a_before.name}} says {{input.msg}}',
                      'answer':{'label':'string','score?':'number'},'before':'load','after':'check'}},
             'steps':{'a':{'type':'task','task':'classify','next':'end','retries':1},
                      'end':{'type':'finish','result':{'label':'{{steps.a.label}}'}}}}""";

    @Test
    void taskRunsWithBeforeAndAfterActions() {
        List<String> prompts = new ArrayList<>();
        Registry reg = new Registry()
                .action("load", c -> j("{'name':'Ann'}"))
                .action("check", c -> null)
                .model(Models.text(c -> {
                    prompts.add(c.prompt());
                    return "```json\n{'label':'refund'}\n```".replace('\'', '"');
                }));
        var r = FlowEngine.simple(reg).run(flow(TASK_FLOW), j("{'msg':'money back'}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status());
        assertEquals("refund", r.result().path("label").asText());
        assertEquals("Customer Ann says money back", prompts.get(0));
    }

    @Test
    void wrongShapeIsRejectedThenFailsAfterRetries() {
        AtomicInteger calls = new AtomicInteger();
        Registry reg = new Registry().action("load", c -> j("{'name':'Ann'}")).action("check", c -> null)
                .model(Models.text(c -> {
                    calls.incrementAndGet();
                    return "{\"label\": 5}";
                }));
        var r = FlowEngine.simple(reg).run(flow(TASK_FLOW), j("{'msg':'x'}"), "u");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertEquals("SHAPE", r.error().path("kind").asText());
        assertEquals(2, calls.get()); // 1 + retries(1)
    }

    @Test
    void afterActionCanRejectForRetry() {
        AtomicInteger n = new AtomicInteger();
        Registry reg = new Registry().action("load", c -> j("{'name':'Ann'}"))
                .action("check", c -> {
                    if (n.incrementAndGet() < 2) throw new IllegalStateException("wrong amount");
                    return null;
                })
                .model(Models.text(c -> "{\"label\":\"ok\"}"));
        var r = FlowEngine.simple(reg).run(flow(TASK_FLOW), j("{'msg':'x'}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status());
        assertEquals(2, n.get());
    }

    // ---- phase 2: straight line, instead-of action, chaining

    @Test
    void straightLineChainsResults() {
        Registry reg = new Registry()
                .action("double", c -> j("{'v':" + c.context().resolve("input.n").asInt() * 2 + "}"))
                .action("inc", c -> j("{'v':" + (c.context().resolve("steps.s1.v").asInt() + 1) + "}"));
        var f = flow("""
                {'name':'line','start':'s1','steps':{
                  's1':{'type':'action','action':'double','next':'s2'},
                  's2':{'type':'action','action':'inc','next':'end'},
                  'end':{'type':'finish','result':{'v':'{{steps.s2.v}}'}}}}""");
        var r = FlowEngine.simple(reg).run(f, j("{'n':20}"), "u");
        assertEquals("41", r.result().path("v").asText());
        assertEquals(List.of(":start t", "s1:action", "s2:action", "end:finish", ":completed").size(),
                FlowEngine.lines(r).size() - 0);
    }

    @Test
    void saveChecksFindProblems() {
        var f = flow("""
                {'name':'bad','start':'x','limits':{'retries':-1},'steps':{
                  's1':{'type':'action','action':'nope','next':'ghost'},
                  's2':{'type':'decide','by':'java','chooser':'c','outcomes':{'a':'ghost'}}}}""");
        List<String> p = FlowValidator.check(f, new Registry());
        assertTrue(p.stream().anyMatch(s -> s.contains("start step 'x'")), p.toString());
        assertTrue(p.stream().anyMatch(s -> s.contains("retries")), p.toString());
        assertTrue(p.stream().anyMatch(s -> s.contains("'nope' is not registered")), p.toString());
        assertTrue(p.stream().anyMatch(s -> s.contains("next 'ghost'")), p.toString());
        assertTrue(p.stream().anyMatch(s -> s.contains("outcome 'a'")), p.toString());
        assertThrows(FlowException.class, () -> FlowEngine.simple(new Registry()).run(f, j("{}"), "u"));
    }

    // ---- phase 3: choosing

    private static final String BRANCH = """
            {'name':'b','start':'d','steps':{
              'd':{'type':'decide','by':'java','chooser':'rule','question':'auto?',
                   'outcomes':{'approve':'yes','reject':'no'},'default':'no'},
              'yes':{'type':'finish','result':{'r':'approved'}},
              'no':{'type':'finish','result':{'r':'rejected'}}}}""";

    @Test
    void javaChooserBranches() {
        Registry reg = new Registry().chooser("rule", c -> c.context().resolve("input.amount").asInt() < 100
                ? "approve" : "reject");
        var e = FlowEngine.simple(reg);
        assertEquals("approved", e.run(flow(BRANCH), j("{'amount':5}"), "u").result().path("r").asText());
        assertEquals("rejected", e.run(flow(BRANCH), j("{'amount':500}"), "u").result().path("r").asText());
    }

    @Test
    void invalidOutcomeUsesDefaultOrFails() {
        Registry reg = new Registry().chooser("rule", c -> "banana");
        var r = FlowEngine.simple(reg).run(flow(BRANCH), j("{}"), "u");
        assertEquals("rejected", r.result().path("r").asText());
        var noDefault = flow(BRANCH.replace(",'default':'no'", ""));
        var r2 = FlowEngine.simple(reg).run(noDefault, j("{}"), "u");
        assertEquals(FlowEngine.Status.FAILED, r2.status());
        assertEquals("CHOOSER", r2.error().path("kind").asText());
    }

    @Test
    void theModelIsAskedTheQuestionWithItsValues() {
        List<String> prompts = new java.util.ArrayList<>();
        Registry reg = new Registry().model(Models.text(c -> {
            prompts.add(c.prompt());
            return "approve";
        }));
        var f = flow(BRANCH.replace("'by':'java','chooser':'rule','question':'auto?'",
                "'by':'llm','agent':'ag','question':'Pay {{input.amount}}?'"));
        var r = FlowEngine.simple(reg).run(f, j("{'amount':5}"), "u");
        assertTrue(prompts.get(0).contains("Question: Pay 5?"), prompts.toString());
        assertEquals("Pay 5?", r.context().decisions().get(0).question());
    }

    @Test
    void modelChoiceIsClosedAndReplayReusesDecisions() {
        AtomicInteger asked = new AtomicInteger();
        Registry reg = new Registry().model(Models.text(c -> {
            asked.incrementAndGet();
            return " approve ";
        }));
        var f = flow(BRANCH.replace("'by':'java','chooser':'rule'", "'by':'llm','agent':'ag'"));
        var e = FlowEngine.simple(reg);
        var first = e.run(f, j("{}"), "u");
        assertEquals("approved", first.result().path("r").asText());
        assertEquals("llm", first.context().decisions().get(0).decidedBy());
        var replay = e.run(f, j("{}"), "u", first.decisions());
        assertEquals("approved", replay.result().path("r").asText());
        assertEquals(1, asked.get(), "replay must not ask the model again");
        assertEquals("recorded", replay.context().decisions().get(0).decidedBy());
    }

    // ---- phase 4: errors

    private static final String ERR = """
            {'name':'e','start':'s','limits':{'retries':2},'onError':{'start':'h','retryLimit':1,'steps':{
                'h':{'type':'decide','by':'java','chooser':'hc','outcomes':{'recover':'rec','again':'ret','fail':'bad'}},
                'rec':{'type':'finish','outcome':'recovered','result':{'why':'{{error.kind}}'}},
                'ret':{'type':'finish','outcome':'retry','retryStep':'s'},
                'bad':{'type':'finish','outcome':'rethrow'}}},
             'steps':{'s':{'type':'action','action':'boom','next':'end'},
                      'end':{'type':'finish','result':{'ok':'yes'}}}}""";

    @Test
    void errorIsRetriedThenHandledAndRecovered() {
        AtomicInteger booms = new AtomicInteger();
        Registry reg = new Registry().action("boom", c -> {
            booms.incrementAndGet();
            throw new Exception("down");
        }).chooser("hc", c -> "recover");
        var r = FlowEngine.simple(reg).run(flow(ERR), j("{}"), "u");
        assertEquals(3, booms.get()); // 1 + 2 retries
        assertEquals(FlowEngine.Status.COMPLETED, r.status());
        assertTrue(r.result().path("recovered").asBoolean());
        assertEquals("ACTION", r.result().path("value").path("why").asText());
        var kinds = r.history().stream().map(FlowEngine.Event::kind).toList();
        assertTrue(kinds.containsAll(List.of("retry", "error", "handler")), kinds.toString());
    }

    @Test
    void handlerCanRetryFromStepWithLimitThenRethrow() {
        AtomicInteger booms = new AtomicInteger();
        Registry reg = new Registry().action("boom", c -> {
            if (booms.incrementAndGet() < 100) throw new Exception("down");
            return j("{}");
        }).chooser("hc", c -> "again");
        // retryLimit 1: second handler call exceeds it -> failed
        var r = FlowEngine.simple(reg).run(flow(ERR), j("{}"), "u");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertTrue(r.error().path("limit").asText().contains("handler retries"));
        assertEquals(6, booms.get());
        // enough budget: succeeds on the retried run
        booms.set(100 - 3); // first walk (3 attempts) fails, retried walk succeeds
        var ok = FlowEngine.simple(reg).run(flow(ERR.replace("'retryLimit':1", "'retryLimit':3")), j("{}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, ok.status());
        assertEquals("yes", ok.result().path("ok").asText());
    }

    @Test
    void rethrowAndDefaultHandlerFailTheRun() {
        Registry reg = new Registry().action("boom", c -> {
            throw new Exception("down");
        }).chooser("hc", c -> "fail");
        assertEquals(FlowEngine.Status.FAILED, FlowEngine.simple(reg).run(flow(ERR), j("{}"), "u").status());
        var noHandler = flow("""
                {'name':'d','start':'s','steps':{'s':{'type':'action','action':'boom','next':'end','retries':0},
                 'end':{'type':'finish'}}}""");
        var r = FlowEngine.simple(reg).run(noHandler, j("{}"), "u");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertEquals("s", r.error().path("step").asText());
        assertEquals(1, r.error().path("attempts").asInt());
    }

    @Test
    void handlerFailureCarriesBothErrors() {
        Registry reg = new Registry().action("boom", c -> {
            throw new Exception("down");
        }).chooser("hc", c -> {
            throw new IllegalStateException("handler broke");
        });
        var r = FlowEngine.simple(reg).run(flow(ERR), j("{}"), "u");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertEquals("CHOOSER", r.error().path("kind").asText());
        assertEquals("ACTION", r.error().path("original").path("kind").asText());
    }

    // ---- concurrency, cancellation, recovery

    private static final String TWO_ACTIONS = """
            {'name':'two','start':'a','steps':{
             'a':{'type':'action','action':'slow','next':'b'},
             'b':{'type':'action','action':'after','next':'end'},
             'end':{'type':'finish','result':{'r':'done'}}}}""";

    @Test
    void cancelDuringAStepStopsTheWalkAndKeepsTheRunCancelled() throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger after = new AtomicInteger();
        Registry reg = new Registry().action("slow", c -> {
            started.countDown();
            assertTrue(release.await(10, java.util.concurrent.TimeUnit.SECONDS));
            return j("{}");
        }).action("after", c -> {
            after.incrementAndGet();
            return j("{}");
        });
        var e = FlowEngine.simple(reg);
        RunRecord rec = e.prepare(flow(TWO_ACTIONS), j("{}"), "u", java.util.Map.of());
        Thread walker = new Thread(() -> e.proceed(rec.runId));
        walker.start();
        assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS));
        e.cancel(rec.runId); // does not wait for the step in progress
        assertEquals(RunRecord.CANCELLED, e.store().load(rec.runId).orElseThrow().status);
        long endedAt = e.store().load(rec.runId).orElseThrow().endedAt;
        release.countDown();
        walker.join(10_000);
        assertFalse(walker.isAlive());
        RunRecord stored = e.store().load(rec.runId).orElseThrow();
        assertEquals(RunRecord.CANCELLED, stored.status, "the walk did not overwrite the cancellation");
        assertEquals(endedAt, stored.endedAt);
        assertEquals(0, after.get(), "no step runs after the cancellation");
    }

    @Test
    void twoConcurrentAnswersWalkTheRunOnce() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        Registry reg = new Registry().action("work", c -> {
            runs.incrementAndGet();
            Thread.sleep(150);
            return j("{}");
        });
        var f = flow("""
                {'name':'q','start':'q','steps':{
                 'q':{'type':'ask','kind':'text','text':'?','next':'w'},
                 'w':{'type':'action','action':'work','next':'end'},
                 'end':{'type':'finish','result':{'r':'{{steps.q}}'}}}}""");
        var e = FlowEngine.simple(reg);
        String id = e.run(f, j("{}"), "u").runId();
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<Throwable> refused = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (String answer : List.of("one", "two")) {
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    e.resume(id, Json.M.getNodeFactory().textNode(answer), "u");
                } catch (FlowException ex) {
                    refused.add(ex);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            t.start();
            threads.add(t);
        }
        go.countDown();
        for (Thread t : threads) t.join(10_000);
        assertEquals(1, runs.get(), "the run was walked once");
        assertEquals(1, refused.size(), "the second answer finds the run no longer waiting");
        assertEquals(RunRecord.COMPLETED, e.store().load(id).orElseThrow().status);
    }

    /** A run left as a crashed process leaves it: running, with the marker of the step it was executing. */
    private static RunRecord crashedIn(FlowEngine e, FlowDef f, String step, String type, String node) {
        RunRecord rec = e.prepare(f, j("{}"), "u", java.util.Map.of());
        rec.status = RunRecord.RUNNING;
        rec.node = node;
        rec.inStep = Json.M.createObjectNode().put("key", step + "#1").put("step", step).put("type", type);
        e.store().save(rec);
        return rec;
    }

    @Test
    void recoveryRunsAnInterruptedActionAgainWithTheSameKey() {
        List<String> keys = new ArrayList<>();
        Registry reg = new Registry().action("slow", c -> {
            keys.add(c.idempotencyKey());
            return j("{}");
        }).action("after", c -> j("{}"));
        RunStore store = new RunStore.Memory();
        RunRecord rec = crashedIn(new FlowEngine(reg, store, FlowLibrary.empty()), flow(TWO_ACTIONS), "a", "action", "n1");

        var restarted = new FlowEngine(reg, store, FlowLibrary.empty());
        var out = restarted.recover(r -> "n1".equals(r.node));
        assertEquals(1, out.size());
        assertEquals(FlowEngine.Status.COMPLETED, out.get(0).status());
        assertEquals(List.of(rec.runId + "/a"), keys);
        assertTrue(FlowEngine.lines(out.get(0)).stream().anyMatch(l -> l.startsWith("a:interrupted")),
                FlowEngine.lines(out.get(0)).toString());
        RunRecord stored = store.load(rec.runId).orElseThrow();
        assertNull(stored.inStep);
        assertTrue(restarted.recover(r -> true).isEmpty(), "a run that ended is not recovered again");
    }

    @Test
    void recoveryFailsAnInterruptedModelTaskInsteadOfRepeatingIt() {
        AtomicInteger calls = new AtomicInteger();
        Registry reg = new Registry().model(Models.text(c -> {
            calls.incrementAndGet();
            return "fine";
        }));
        var f = flow("""
                {'name':'m','start':'t','tasks':{'w':{'agent':'ag','prompt':'go'}},
                 'steps':{'t':{'type':'task','task':'w','next':'end'},'end':{'type':'finish'}}}""");
        RunStore store = new RunStore.Memory();
        RunRecord rec = crashedIn(new FlowEngine(reg, store, FlowLibrary.empty()), f, "t", "task", "n1");

        var out = new FlowEngine(reg, store, FlowLibrary.empty()).recover(r -> true);
        assertEquals(FlowEngine.Status.FAILED, out.get(0).status());
        assertEquals("INTERRUPTED", out.get(0).error().path("kind").asText());
        assertEquals(0, calls.get(), "the model is not called again");
        assertEquals(RunRecord.FAILED, store.load(rec.runId).orElseThrow().status);
    }

    @Test
    void recoveryTakesOnlyTheRunsItIsGiven() {
        Registry reg = new Registry().action("slow", c -> j("{}")).action("after", c -> j("{}"));
        RunStore store = new RunStore.Memory();
        var e = new FlowEngine(reg, store, FlowLibrary.empty());
        RunRecord other = crashedIn(e, flow(TWO_ACTIONS), "a", "action", "n2");
        assertTrue(e.recover(r -> "n1".equals(r.node)).isEmpty());
        assertEquals(RunRecord.RUNNING, store.load(other.runId).orElseThrow().status);
    }

    @Test
    void aNodeTakesItsOwnRunsAtStartAndOnlyTheRunsOfDeadNodesLater() {
        Registry reg = new Registry().action("slow", c -> j("{}")).action("after", c -> j("{}"));
        RunStore store = new RunStore.Memory();
        var e = new FlowEngine(reg, store, FlowLibrary.empty());
        RunRecord mine = crashedIn(e, flow(TWO_ACTIONS), "a", "action", "n1");
        RunRecord live = crashedIn(e, flow(TWO_ACTIONS), "a", "action", "n2");
        RunRecord dead = crashedIn(e, flow(TWO_ACTIONS), "a", "action", "n3");
        var w = new Workflows(reg, store, new FlowStore.Memory(), new TaskStore.Memory(), u -> java.util.Set.of(),
                () -> "admin", null).nodes(new RunNodes() {
            public String nodeId() {
                return "n1";
            }

            public boolean alive(String node) {
                return node.equals("n2");
            }

            public boolean runAsLeader(String job, java.time.Duration hold, Runnable task) {
                task.run();
                return true;
            }
        });
        assertEquals(List.of(dead.runId), w.recover(false).stream().map(FlowEngine.RunResult::runId).toList(),
                "later sweeps take the runs of dead nodes only");
        assertEquals(List.of(mine.runId), w.recover(true).stream().map(FlowEngine.RunResult::runId).toList(),
                "at start the node takes its own runs");
        assertEquals(RunRecord.RUNNING, store.load(live.runId).orElseThrow().status, "a live node's run is left alone");
        assertEquals("n1", store.load(dead.runId).orElseThrow().node, "the run now belongs to the node that took it");
    }

    @Test
    void walkThatCancelsItselfThroughAStaleRecordStops() {
        Registry reg = new Registry().action("slow", c -> j("{}")).action("after", c -> j("{}"));
        RunStore store = new RunStore.Memory();
        var e = new FlowEngine(reg, store, FlowLibrary.empty());
        RunRecord rec = e.prepare(flow(TWO_ACTIONS), j("{}"), "u", java.util.Map.of());
        e.cancel(rec.runId);
        e.proceed(rec.runId); // a cancelled run is not walked
        assertThrows(FlowException.class, () -> e.accept(rec.runId, j("'x'"), "u"));
        assertThrows(StepRunner.RunEnded.class, () -> e.store().save(rec), "an ended run is never overwritten");
        RunRecord stored = store.load(rec.runId).orElseThrow();
        assertEquals(RunRecord.CANCELLED, stored.status);
        assertTrue(stored.results.isEmpty());
    }

    @Test
    void snapshotIsIndependentOfLaterEdits() {
        var f = flow(BRANCH);
        var snap = f.snapshot();
        ((com.fasterxml.jackson.databind.node.ObjectNode) f.doc()).put("name", "changed");
        assertEquals("b", snap.name());
    }
}
