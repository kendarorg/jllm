package org.kendar.llm.workflows;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TaskApprovalTest {
    private static FlowDef flow(String s) {
        return FlowDef.parse(s.replace('\'', '"'));
    }

    private static final String TASK = "'tasks':{'pay':{'agent':'payer','prompt':'pay','answer':'text'}},"
            + "'steps':{'a':{'type':'task','task':'pay','next':'end'},'end':{'type':'finish','result':{'r':'{{steps.a}}'}}}}";

    /** A model whose agent needs 'pay' approved before it answers. */
    private static Registry payer(List<Set<String>> seen, List<String> titles) {
        return new Registry().model(c -> {
            seen.add(c.approved());
            titles.add(c.title());
            if (!c.approved().contains("pay")) return Models.needsApproval("pay");
            return Models.ok("paid");
        });
    }

    @Test
    void attendedFlowAsksTheUserThenRunsTheTaskWithTheToolAllowed() {
        List<Set<String>> seen = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        var e = FlowEngine.simple(payer(seen, titles));
        var r = e.run(flow("{'name':'p','start':'a'," + TASK), j("{}"), "ann");
        assertEquals(FlowEngine.Status.WAITING, r.status());
        assertEquals("Allow the tool 'pay'?", r.pending().title());
        r = e.resume(r.runId(), j("'approve'"), "ann");
        assertEquals(FlowEngine.Status.COMPLETED, r.status());
        assertEquals("paid", r.result().path("r").asText());
        assertEquals(Set.of("pay"), seen.get(seen.size() - 1));
        assertTrue(titles.get(0).startsWith("flow: p "), titles.get(0));
    }

    @Test
    void refusingTheToolFailsTheStepWithAPermissionError() {
        var e = FlowEngine.simple(payer(new ArrayList<>(), new ArrayList<>()));
        var r = e.run(flow("{'name':'p','start':'a'," + TASK), j("{}"), "ann");
        r = e.resume(r.runId(), j("'deny'"), "ann");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertEquals("PERMISSION", r.error().path("kind").asText());
    }

    @Test
    void unattendedFlowGetsADeniedResultAndGoesOn() {
        List<RunRequest.Approvals> flags = new ArrayList<>();
        var e = FlowEngine.simple(new Registry().model(c -> {
            flags.add(c.approvals());
            if (!c.approved().contains("pay")) { // the host denies the call, the model sees the denial and answers
                return Models.deniedThenAnswered("could not pay: denied: unattended run, no one can approve pay", "pay");
            }
            return Models.ok("paid");
        }));
        var r = e.run(flow("{'name':'p','unattended':true,'start':'a'," + TASK), j("{}"), "ann");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), "no question, the flow is not failed");
        assertTrue(r.result().path("r").asText().startsWith("could not pay"));
        assertEquals(List.of(RunRequest.Approvals.DENY), flags);
        var denied = r.history().stream().filter(ev -> ev.kind().equals("denied")).toList();
        assertEquals(1, denied.size(), "counted in the journal");
        assertEquals("pay", denied.get(0).data().path("tool").asText());
        assertTrue(denied.get(0).detail().contains("pay"));
    }

    @Test
    void anAttendedFlowIsNotMarkedUnattended() {
        List<RunRequest.Approvals> flags = new ArrayList<>();
        var e = FlowEngine.simple(new Registry().model(Models.text(c -> {
            flags.add(c.approvals());
            return "ok";
        })));
        e.run(flow("{'name':'p','start':'a'," + TASK), j("{}"), "ann");
        assertEquals(List.of(RunRequest.Approvals.COLLECT), flags);
    }

    @Test
    void anUnattendedTaskThatWasDeniedEverythingAndSaidNothingFailsWithAPermissionError() {
        var e = FlowEngine.simple(new Registry().model(c -> Models.deniedThenAnswered("", "pay")));
        var r = e.run(flow("{'name':'p','unattended':true,'start':'a'," + TASK), j("{}"), "ann");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertEquals("PERMISSION", r.error().path("kind").asText());
    }

    @Test
    void anApprovedToolThatIsStillRefusedFailsInsteadOfAskingAgain() {
        var e = FlowEngine.simple(new Registry().model(c -> Models.needsApproval("pay")));
        var r = e.run(flow("{'name':'p','start':'a'," + TASK), j("{}"), "ann");
        r = e.resume(r.runId(), j("'approve'"), "ann");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertEquals("PERMISSION", r.error().path("kind").asText());
        assertTrue(r.error().path("message").asText().contains("Approval needed for pay"));
    }

    @Test
    void everyModelCallCarriesATimeoutTaskThenFlowThenHostDefault() {
        List<java.time.Duration> seen = new ArrayList<>();
        var reg = new Registry().model(Models.text(c -> {
            seen.add(c.timeout());
            return "x";
        }));
        var e = FlowEngine.simple(reg);
        e.run(flow("{'name':'p','start':'a'," + TASK), j("{}"), "ann");
        e.run(flow("{'name':'p','timeoutSeconds':90,'start':'a'," + TASK), j("{}"), "ann");
        e.run(flow("{'name':'p','timeoutSeconds':90,'start':'a'," + TASK.replace("'agent':'payer'",
                "'agent':'payer','timeoutSeconds':5")), j("{}"), "ann");
        reg.taskTimeout(() -> java.time.Duration.ofSeconds(7));
        e.run(flow("{'name':'p','start':'a'," + TASK), j("{}"), "ann");
        assertEquals(List.of(Registry.DEFAULT_TASK_TIMEOUT, java.time.Duration.ofSeconds(90),
                java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(7)), seen);
    }

    @Test
    void aTimedOutTaskFailsTheStepAndABadTimeoutIsRefusedAtSave() {
        var reg = new Registry().model(c -> new RunResult("", RunStatus.TIMEOUT,
                org.kendar.llm.harness.llm.Usage.ZERO, 1, List.of()));
        var r = FlowEngine.simple(reg).run(flow("{'name':'p','start':'a'," + TASK), j("{}"), "ann");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertTrue(r.error().path("message").asText().contains("timed out"), r.error().toString());
        for (String bad : new String[]{"'timeoutSeconds':0", "'timeoutSeconds':'soon'"}) {
            assertFalse(FlowValidator.check(flow("{'name':'p'," + bad + ",'start':'a'," + TASK), reg).isEmpty());
        }
        assertFalse(FlowValidator.check(flow("{'name':'p','start':'a'," + TASK.replace("'agent':'payer'",
                "'agent':'payer','timeoutSeconds':-1")), reg).isEmpty());
        reg.taskTimeout(() -> java.time.Duration.ZERO);
        assertThrows(IllegalArgumentException.class, reg::taskTimeout);
    }

    private static com.fasterxml.jackson.databind.JsonNode j(String s) {
        return Json.parse(s.replace('\'', '"'));
    }
}
