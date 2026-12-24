package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.workflows.RunStartGate;
import org.kendar.llm.harness.workflows.RunsDisabledException;

import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** The kill switch of the host stops every flow start path for non-administrators. */
class RunStartGateTest {
    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path dir;

    @Test
    void aDisabledSwitchRefusesFlowStartsExceptForAdministrators() throws Exception {
        AtomicBoolean off = new AtomicBoolean();
        RunStartGate gate = admin -> off.get() && !admin ? "Runs are disabled" : null;
        var api = WorkflowApiImpl.create(new Registry().action("noop", c -> null),
                new RunStore.Files(dir.resolve("runs")), new FlowStore.Files(dir.resolve("flows")),
                new TaskStore.Files(dir.resolve("tasks")), () -> "admin", null, () -> gate);
        var flow = M.readTree("{\"name\":\"f\",\"start\":\"s\",\"steps\":{\"s\":{\"type\":\"finish\"}}}");
        api.save("rita", Set.of("admin"), "personal", flow);
        api.save("gus", Set.of("user"), "personal", flow);

        assertEquals("completed", api.start("gus", Set.of("user"), "f", "personal", null, null).path("status").asText());

        off.set(true);
        assertThrows(RunsDisabledException.class, () -> api.start("gus", Set.of("user"), "f", "personal", null, null));
        assertThrows(RunsDisabledException.class, () -> api.prepareStart("gus", Set.of("user"), "f", "personal", null));
        assertThrows(RunsDisabledException.class, () -> api.prepareTaskRun("gus", Set.of("user"), "t", "personal", null, null));
        assertThrows(RunsDisabledException.class, () -> api.proceed("gus", Set.of("user"), "x"));
        assertThrows(RunsDisabledException.class, () -> api.prepareAnswer("gus", Set.of("user"), "x", null));
        assertThrows(RunsDisabledException.class, () -> api.answer("gus", Set.of("user"), "x", null));
        assertThrows(RunsDisabledException.class, () -> api.request("gus", Set.of("user"), "x", "k", null));
        // reading stays possible, and an administrator is never refused
        assertNotNull(api.list("gus", Set.of("user")));
        assertEquals("completed", api.start("rita", Set.of("admin"), "f", "personal", null, null).path("status").asText());

        off.set(false);
        assertEquals("completed", api.start("gus", Set.of("user"), "f", "personal", null, null).path("status").asText());
    }
}
