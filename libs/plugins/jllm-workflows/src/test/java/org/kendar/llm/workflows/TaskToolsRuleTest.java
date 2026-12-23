package org.kendar.llm.workflows;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.run.AgentRuns;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The agent loop runs for a task only with a non-empty tools list or an agent that lists tools. */
class TaskToolsRuleTest {
    private static final class Fake implements AgentRuns {
        final AtomicReference<RunRequest> seen = new AtomicReference<>();

        @Override public RunResult execute(RunRequest request) {
            seen.set(request);
            return Models.ok("x");
        }

        @Override public boolean agentListsTools(String agent) {
            return "dev".equals(agent);
        }

        @Override public String classify(String principal, String system, String user) {
            return "";
        }
    }

    private static List<String> sentTools(String agent, List<String> tools) {
        Fake f = new Fake();
        WorkflowsPlugin.execute(f, new RunRequest("ann", agent, null, "Hi", tools, null, null, null, null, Duration.ofSeconds(5), null));
        return f.seen.get().tools();
    }

    @Test
    void noToolsKeyAndAnAgentWithoutToolsIsPlain() {
        assertEquals(List.of(), sentTools("general", null));
        assertEquals(List.of(), sentTools(null, null));
        assertEquals(List.of(), sentTools("general", List.of()));
    }

    @Test
    void aToolListOrAnAgentWithToolsRunsTheLoop() {
        assertEquals(List.of("read_file"), sentTools("general", List.of("read_file")));
        assertEquals(List.of("*"), sentTools("general", List.of("*")));
        assertNull(sentTools("dev", null), "the agent's own tools");
    }

    @Test
    void theTaskToolsKeyIsReadAsTheRule() {
        assertNull(StepRunner.taskTools(new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()));
    }
}
