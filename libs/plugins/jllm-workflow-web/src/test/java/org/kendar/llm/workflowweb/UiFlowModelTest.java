package org.kendar.llm.workflowweb;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiRuntime;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/** The flow designer without its page: {@code flowModel.js}, {@code flowCheck.js} and {@code flowLayout.js}. */
class UiFlowModelTest {

    /** a (task) -> d (decide: yes -> end, no -> a); handler: fail. */
    private static final String FLOW = """
            const flow = () => ({name: 'f', start: 'a', tasks: {t: {prompt: 'p {{input.topic}}', agent: 'x'}},
              steps: {
                a: {type: 'task', task: 't', next: 'd'},
                d: {type: 'decide', by: 'user', question: '?', outcomes: {yes: 'end', no: 'a'}},
                end: {type: 'finish'}},
              onError: {start: 'fail', steps: {fail: {type: 'finish', outcome: 'retry', retryStep: 'a'}}}});
            """;

    private final UiRuntime ui = new UiRuntime(new UiStub().plugin(new WorkflowWebPlugin()), false);

    @AfterEach
    void close() {
        ui.close();
    }

    private JsonNode run(String module, String body) {
        return ui.json("plugins/jllm-workflow-web/ui/" + module, "m => { " + FLOW + body + " }");
    }

    @Test
    void renamingAStepFixesEveryReference() {
        JsonNode f = run("flowModel.js", "const f = flow(); f.ok = m.renameStep(f, 'main', 'a', 'first'); return f;");
        assertTrue(f.path("ok").asBoolean());
        assertEquals("first", f.path("start").asText());
        assertEquals("first", f.at("/steps/d/outcomes/no").asText());
        assertEquals("first", f.at("/onError/steps/fail/retryStep").asText());
        assertEquals("first", f.path("steps").fieldNames().next(), "the order of the steps is kept");
        assertFalse(run("flowModel.js", "return m.renameStep(flow(), 'main', 'a', 'end');").asBoolean(), "the id is taken");
    }

    @Test
    void anInsertedStepIsSplicedAfterTheChosenOne() {
        JsonNode f = run("flowModel.js", "const f = flow(); f.id = m.insertStep(f, 'action', 'a'); return f;");
        assertEquals("action", f.path("id").asText());
        assertEquals("action", f.at("/steps/a/next").asText());
        assertEquals("d", f.at("/steps/action/next").asText());
    }

    @Test
    void slotsAreTheInputsAndTheEarlierSteps() {
        String slots = run("flowModel.js", "return m.slotsFor(flow(), 'main', 'end');").toString();
        for (String s : new String[]{"{{input.topic}}", "{{steps.a}}", "{{steps.d}}", "{{user}}"}) assertTrue(slots.contains(s), slots);
        assertFalse(slots.contains("{{error."), slots);
        assertFalse(slots.contains("{{steps.end}}"), slots);
    }

    @Test
    void aGoodFlowHasNoProblems() {
        assertEquals("{\"byStep\":{},\"flow\":[]}", run("flowCheck.js", "return m.checkFlow(flow());").toString());
    }

    @Test
    void problemsAreReportedOnTheirStep() {
        JsonNode p = run("flowCheck.js", """
                const f = flow();
                f.name = ' ';
                f.steps.a.task = 'gone';
                f.steps.d.outcomes.yes = 'nowhere';
                f.onError.steps.fail.retryStep = 'x';
                return m.checkFlow(f);""");
        assertEquals("unknown task 'gone'", p.path("byStep").path("main/a").get(0).asText());
        assertEquals("outcome 'yes' leads to unknown step 'nowhere'", p.path("byStep").path("main/d").get(0).asText());
        assertEquals("not reachable from the start step (warning)", p.path("byStep").path("main/end").get(0).asText());
        assertEquals("retry points to an unknown main step", p.path("byStep").path("handler/fail").get(0).asText());
        assertEquals("[\"The flow has no name\",\"No finish step can be reached from the start\"]", p.path("flow").toString());
    }

    @Test
    void serverErrorsGoToTheirStepOnce() {
        JsonNode p = run("flowCheck.js", """
                const s = m.mapServerErrors(["step 'a': bad", "onError.step 'fail': worse", 'no such role']);
                return m.mergeProblems(s, s);""");
        assertEquals("{\"byStep\":{\"main/a\":[\"bad\"],\"handler/fail\":[\"worse\"]},\"flow\":[\"no such role\"]}", p.toString());
    }

    @Test
    void theDrawingGoesFromLeftToRightAndLoopsBelow() {
        JsonNode l = run("flowLayout.js", "return m.layout(flow());");
        assertEquals(0, l.at("/nodes/a/col").asInt());
        assertEquals(1, l.at("/nodes/d/col").asInt());
        assertEquals(2, l.at("/nodes/end/col").asInt());
        for (JsonNode e : l.path("edges")) {
            assertEquals(e.path("label").asText().equals("no"), e.path("back").asBoolean(), e.toString());
        }
    }

    @Test
    void aReferenceToAMissingStepIsKeptAsMissing() {
        JsonNode l = run("flowLayout.js", "const f = flow(); f.steps.a.next = 'gone'; return m.layout(f);");
        assertTrue(l.path("edges").get(0).path("missing").asBoolean(), l.toString());
    }
}
