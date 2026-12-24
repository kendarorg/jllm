package org.kendar.llm.harness.settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.ScriptedModel;
import static org.kendar.llm.harness.HarnessTestSupport.config;

/** {@code execution.subAgentTimeoutSeconds} and {@code subAgentBatchTimeoutSeconds}: positive defaults, validated. */
class ExecutionTimeoutSettingsTest {

    @TempDir
    Path dir;

    private HarnessSettings load(String json) throws Exception {
        return HarnessSettingsLoader.load(Files.writeString(dir.resolve("s.json"), json));
    }

    @Test
    void defaultsArePositive() throws Exception {
        for (String json : new String[]{"{}", "{\"execution\":{\"maxParallel\":2}}"}) {
            HarnessSettings s = load(json);
            assertEquals(Duration.ofSeconds(ExecutionSettings.DEFAULT_SUB_AGENT_TIMEOUT_SECONDS), s.subAgentTimeout());
            assertEquals(Duration.ofSeconds(ExecutionSettings.DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS),
                    s.subAgentBatchTimeout());
        }
        assertTrue(ExecutionSettings.DEFAULT_SUB_AGENT_TIMEOUT_SECONDS > 0);
        assertTrue(ExecutionSettings.DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS
                >= ExecutionSettings.DEFAULT_SUB_AGENT_TIMEOUT_SECONDS);
    }

    @Test
    void theKeysSetThem() throws Exception {
        HarnessSettings s = load("{\"execution\":{\"subAgentTimeoutSeconds\":30,\"subAgentBatchTimeoutSeconds\":90}}");

        assertEquals(Duration.ofSeconds(30), s.subAgentTimeout());
        assertEquals(Duration.ofSeconds(90), s.subAgentBatchTimeout());
    }

    @Test
    void zeroAndNegativeValuesAreRejectedNeverMeaningNone() throws Exception {
        for (String bad : new String[]{"0", "-1"}) {
            HarnessSettings a = load("{\"execution\":{\"subAgentTimeoutSeconds\":" + bad + "}}");
            assertThrows(IllegalArgumentException.class, a::subAgentTimeout, bad);
            HarnessSettings b = load("{\"execution\":{\"subAgentBatchTimeoutSeconds\":" + bad + "}}");
            assertThrows(IllegalArgumentException.class, b::subAgentBatchTimeout, bad);
        }
    }

    @Test
    void aHarnessWithAnInvalidTimeoutDoesNotStart() throws Exception {
        HarnessSettings s = load("{\"execution\":{\"subAgentTimeoutSeconds\":0}}");

        assertThrows(IllegalArgumentException.class, () -> new AgentHarnessBuilder().modelClient(new ScriptedModel())
                .config(config(dir)).settings(s).build());
    }
}
