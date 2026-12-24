package org.kendar.llm.harness.identity;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UserLifecycleTest {

    @Test
    void runsEveryStepInOrderWithTheUserId() {
        List<String> seen = new ArrayList<>();
        var l = new UserLifecycle().register("a", u -> seen.add("a:" + u)).register("b", u -> seen.add("b:" + u));
        var r = l.drop("rita");
        assertTrue(r.complete());
        assertEquals(List.of("a", "b"), r.done());
        assertEquals(List.of("a:rita", "b:rita"), seen);
        assertEquals(List.of("a", "b"), l.steps());
    }

    @Test
    void aFailingStepDoesNotStopTheOthersAndIsReported() {
        List<String> seen = new ArrayList<>();
        var l = new UserLifecycle().register("key", u -> { throw new IllegalStateException("down"); })
                .register("sandbox", seen::add);
        var r = l.drop("rita");
        assertFalse(r.complete());
        assertEquals(List.of("sandbox"), r.done());
        assertEquals("down", r.failed().get("key"));
        assertEquals(List.of("rita"), seen);
    }

    @Test
    void invalidInputIsRefused() {
        var l = new UserLifecycle();
        assertThrows(IllegalArgumentException.class, () -> l.register(" ", u -> { }));
        assertThrows(IllegalArgumentException.class, () -> l.drop(null));
        assertTrue(l.drop("x").complete(), "no step is a complete drop");
    }

    @Test
    void phasesRunInOrderWhateverTheRegistrationOrder() {
        List<String> seen = new ArrayList<>();
        var l = new UserLifecycle().register("user", UserLifecycle.Phase.ACCOUNT, u -> seen.add("user"))
                .register("data", u -> seen.add("data")).register("sessions", UserLifecycle.Phase.REVOKE, u -> seen.add("sessions"));
        assertEquals(List.of("sessions", "data", "user"), l.steps());
        assertTrue(l.drop("rita").complete());
        assertEquals(List.of("sessions", "data", "user"), seen);
    }

    @Test
    void aFailedDataStepKeepsTheUserRowAndALaterPhaseIsSkipped() {
        List<String> seen = new ArrayList<>();
        var l = new UserLifecycle().register("sessions", UserLifecycle.Phase.REVOKE, u -> seen.add("sessions"))
                .register("a", u -> { throw new IllegalStateException("down"); }).register("b", u -> seen.add("b"))
                .register("user", UserLifecycle.Phase.ACCOUNT, u -> seen.add("user"));
        var r = l.drop("rita");
        assertFalse(r.complete());
        assertEquals(List.of("sessions", "b"), seen);
        assertEquals(List.of("user"), r.skipped());
        assertTrue(r.summary().contains("a FAILED (down)") && r.summary().contains("user skipped"));
    }

    @Test
    void exportWritesOneFolderPerSectionAndAManifestAndSurvivesAFailingSection() throws Exception {
        var l = new UserLifecycle().registerExport("notes", (u, sink) -> sink.json("n.json", java.util.Map.of("user", u)))
                .registerExport("broken", (u, sink) -> { throw new IllegalStateException("no"); });
        var out = new java.io.ByteArrayOutputStream();
        var r = l.export("rita", out);
        assertEquals(List.of("notes"), r.done());
        assertEquals("no", r.failed().get("broken"));
        var names = new ArrayList<String>();
        try (var z = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(out.toByteArray()))) {
            for (var e = z.getNextEntry(); e != null; e = z.getNextEntry()) names.add(e.getName());
        }
        assertEquals(List.of("notes/n.json", "manifest.json"), names);
    }

    @Test
    void revokeRunsOnlyTheRevokeStepsAndKeepsTheData() {
        List<String> seen = new ArrayList<>();
        var l = new UserLifecycle().register("sessions", UserLifecycle.Phase.REVOKE, u -> seen.add("sessions"))
                .register("sandbox-stop", UserLifecycle.Phase.REVOKE, u -> seen.add("stop"))
                .register("chats", u -> seen.add("chats")).register("user", UserLifecycle.Phase.ACCOUNT, u -> seen.add("user"));
        var r = l.revoke("rita");
        assertTrue(r.complete());
        assertEquals(List.of("sessions", "sandbox-stop"), r.done());
        assertEquals(List.of("sessions", "stop"), seen);
        assertTrue(r.skipped().isEmpty(), "the data and account phases are not even skipped: they are not asked for");
        assertThrows(IllegalArgumentException.class, () -> l.revoke(" "));
    }

    @Test
    void aFailingRevokeStepIsReportedAndTheOthersRun() {
        List<String> seen = new ArrayList<>();
        var l = new UserLifecycle().register("a", UserLifecycle.Phase.REVOKE, u -> { throw new IllegalStateException("down"); })
                .register("b", UserLifecycle.Phase.REVOKE, seen::add);
        var r = l.revoke("rita");
        assertFalse(r.complete());
        assertEquals("down", r.failed().get("a"));
        assertEquals(List.of("rita"), seen);
    }
}
