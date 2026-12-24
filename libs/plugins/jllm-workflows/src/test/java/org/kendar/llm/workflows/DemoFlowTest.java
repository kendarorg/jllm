package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The demo flow shipped by the web host (E31) passes the save-time checks and runs. */
class DemoFlowTest {

    @TempDir
    Path dir;

    @Test
    void theShippedDemoFlowIsValidAndRuns() throws Exception {
        Path file = Path.of("..", "..", "web", "jllm-web-commons", "src", "main", "resources", "demo", "flows",
                "getting-started-summary.json");
        JsonNode flow = new ObjectMapper().readTree(Files.readString(file));
        var api = WorkflowApiImpl.create(new Registry().model(Models.text(c -> "- point one\nTakeaway: fine")),
                new RunStore.Files(dir.resolve("runs")), new FlowStore.Files(dir.resolve("flows")),
                new TaskStore.Files(dir.resolve("tasks")), () -> "admin", null);
        assertEquals(0, api.validate("admin", Set.of("admin"), "global", flow).path("errors").size(),
                api.validate("admin", Set.of("admin"), "global", flow).toString());
        api.save("admin", Set.of("admin"), "global", flow);
        assertEquals("completed", api.start("rita", Set.of("user"), "getting-started-summary", "global",
                new ObjectMapper().readTree("{\"text\":\"hello\"}"), null).path("status").asText());
    }
}
