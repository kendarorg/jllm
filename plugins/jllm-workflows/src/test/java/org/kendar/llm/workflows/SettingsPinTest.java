package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** A run records the settings it started with and reports (or refuses) a resume under different ones. */
class SettingsPinTest {
    private static JsonNode j(String s) {
        return Json.parse(s.replace('\'', '"'));
    }

    private static FlowDef flow(String extra) {
        return FlowDef.parse(("{'name':'w'," + extra + "'start':'q','steps':{'q':{'type':'ask','kind':'text','text':'?',"
                + "'next':'end'},'end':{'type':'finish','result':{'a':'{{steps.q}}'}}}}").replace('\'', '"'));
    }

    @Test
    void resumeReportsTheDifferenceAndKeepsThePinnedValues() {
        var current = new AtomicReference<>(Map.of("model", "m1"));
        var e = FlowEngine.simple(new Registry().settings(current::get));
        var r = e.run(flow(""), j("{}"), "u");
        assertEquals("m1", e.store().load(r.runId()).orElseThrow().pinned.path("model").asText());
        assertNull(e.store().load(r.runId()).orElseThrow().drift);
        current.set(Map.of("model", "m2"));
        r = e.resume(r.runId(), j("'x'"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status());
        RunRecord rec = e.store().load(r.runId()).orElseThrow();
        assertEquals("m1", rec.pinned.path("model").asText());
        assertEquals("m2", rec.drift.path("model").path("current").asText());
        assertEquals("m1", WorkflowApiImpl.view(rec).path("drift").path("model").path("pinned").asText());
        assertTrue(r.history().stream().anyMatch(ev -> ev.kind().equals("settings-drift")));
    }

    @Test
    void noDifferenceNoReport() {
        var e = FlowEngine.simple(new Registry().settings(() -> Map.of("model", "m1")));
        var r = e.run(flow(""), j("{}"), "u");
        r = e.resume(r.runId(), j("'x'"), "u");
        assertTrue(r.history().stream().noneMatch(ev -> ev.kind().equals("settings-drift")));
    }

    @Test
    void aFlowCanRefuseToResumeUnderOtherSettings() {
        var current = new AtomicReference<>(Map.of("model", "m1"));
        var e = FlowEngine.simple(new Registry().settings(current::get));
        var r = e.run(flow("'onSettingsDrift':'fail',"), j("{}"), "u");
        current.set(Map.of("model", "m2"));
        r = e.resume(r.runId(), j("'x'"), "u");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertEquals("m2", r.error().path("drift").path("model").path("current").asText());
    }
}
