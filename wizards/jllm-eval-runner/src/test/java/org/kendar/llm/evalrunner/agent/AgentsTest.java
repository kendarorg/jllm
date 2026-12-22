package org.kendar.llm.evalrunner.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.report.PyJson;
import org.kendar.llm.evalrunner.run.JllmResult;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The agent runs shared by the benches: proxy, opencode, mini and jllm commands. No network, Docker or LLM. */
class AgentsTest {

    private static final Tuning TUNING = new Tuning(50, "high", 1000, 100000, 1.0, 100000);

    @Test
    void aProxyLogThatDoesNotMatchIsReported() throws IOException {
        JsonNode summary = PyJson.MAPPER.readTree("{\"forwarded\": 2}");
        String two = "{\"path\": \"a\"}\n{\"path\": \"b\"}\n{\"refused\": true}\n";
        assertNull(ModelProxy.mismatch(summary, two));
        assertEquals("proxy: 1 calls recorded, 2 forwarded", ModelProxy.mismatch(summary, "{\"path\": \"a\"}\n"));
    }

    @Test
    void theProxyKeepsThePathOfTheEndpoint() {
        assertEquals("http://127.0.0.1:8787", ModelProxy.harnessUrl(ModelProxy.upstream("anthropic", null)));
        assertEquals("http://127.0.0.1:8787/v1", ModelProxy.harnessUrl(ModelProxy.upstream("llamacpp", "http://gpu:8080/v1/")));
        assertThrows(IllegalArgumentException.class, () -> ModelProxy.upstream("gemini", null));
    }

    @Test
    void harnessThinkingIsKeptApartFromItsOtherFigures() {
        ObjectNode mini = Agents.parseTraj("""
                {"messages": [{"role": "assistant", "usage": {"prompt_tokens": 100, "completion_tokens": 40,
                  "completion_tokens_details": {"reasoning_tokens": 25}}}]}""");
        assertEquals(25, mini.get("reasoning").asLong());
        JllmResult r = AgentRun.tokensResult(new Exec(0, "", ""), mini);
        assertEquals(new JllmResult.Usage(100, 40, 0, 0, 25), r.usage());
        assertEquals(new JllmResult.Usage(1, 2, 3, 4, 5), JllmResult.fromJson(PyJson.MAPPER.createObjectNode().put("outcome", "completed")
                .set("usage", PyJson.MAPPER.createObjectNode().put("input", 1).put("output", 2).put("cacheRead", 3)
                        .put("cacheCreation", 4).put("thinking", 5))).usage());
    }

    @Test
    void openCodeConfigCommandAndEvents() {
        ObjectNode cfg = Agents.opencodeConfig("llamacpp", "qwen", "http://h/v1", TUNING);
        Map<String, String> env = Agents.opencodeEnv(cfg, Map.of("OPENAI_API_KEY", "secret"), "/usr/bin");
        assertEquals("secret", env.get(Agents.KEY_ENV));
        assertFalse(env.get("OPENCODE_CONFIG_CONTENT").contains("secret"));
        assertTrue(env.get("OPENCODE_CONFIG_CONTENT").contains("\"apiKey\": \"{env:OPENCODE_ENDPOINT_KEY}\""));
        assertEquals("/opencode:/usr/bin", env.get("PATH"));
        assertEquals("none", Agents.opencodeEnv(cfg, Map.of(), "/usr/bin").get(Agents.KEY_ENV));
        assertEquals(50, cfg.at("/agent/build/steps").asInt());
        assertEquals("@ai-sdk/openai-compatible", cfg.at("/provider/endpoint/npm").asText());
        assertEquals("http://h/v1", cfg.at("/provider/endpoint/options/baseURL").asText());
        // an Anthropic endpoint: the proxy with /v1, the thinking effort of the run
        ObjectNode native_ = Agents.opencodeConfig("anthropic", "claude-haiku-5-5", "http://127.0.0.1:8787",
                new Tuning(50, "medium", 1000, 100000, 1.0, 100000));
        assertEquals("@ai-sdk/anthropic", native_.at("/provider/endpoint/npm").asText());
        assertEquals("http://127.0.0.1:8787/v1", native_.at("/provider/endpoint/options/baseURL").asText());
        assertEquals("medium", native_.at("/provider/endpoint/models/claude-haiku-5-5/options/reasoningEffort").asText());
        assertEquals("cd /testbed && exec /opencode/opencode run --format json --agent build -m endpoint/qwen "
                + "\"$(cat /opencode/prompt.txt)\" > /jllm/out/opencode-events.jsonl", Agents.opencodeCommand("qwen", "/testbed"));
        ObjectNode t = Agents.parseEvents("junk\n{\"part\":{\"type\":\"step-finish\",\"tokens\":{\"input\":10,\"output\":2,"
                + "\"cache\":{\"read\":5}}}}\n{\"part\":{\"type\":\"text\"}}\n{\"part\":{\"type\":\"step-finish\",\"tokens\":{\"input\":1}}}");
        assertEquals("{\"input\": 11, \"output\": 2, \"reasoning\": 0, \"cache_read\": 5, \"cache_creation\": 0, \"steps\": 2}",
                PyJson.dumps(t));
        assertEquals("https://github.com/sst/opencode/releases/download/v1.2.3/opencode-linux-x64.tar.gz",
                Agents.opencodeUrl("download/v1.2.3"));
    }

    @Test
    void theJllmScriptReadsThePromptFromAFile() {
        AgentRun.Setup s = new AgentRun.Setup("jllm", null, null, null, null, Map.of("ANTHROPIC_API_KEY", "k"), null, null, null,
                TUNING, "1g", true, Map.of(), null);
        AgentRun.Place p = new AgentRun.Place("/testbed", java.util.List.of("/testbed"), "python3", (Path) null, "/usr/bin");
        String script = AgentRun.jllmScript(s, p, 60);
        assertTrue(script.startsWith("p=\"$(cat /jllm/prompt.txt; printf x)\"; p=\"${p%x}\"; exec /jllm/jre/bin/java -Xmx1g "), script);
        assertTrue(script.endsWith(" --prompt \"$p\""), script);
        Map<String, String> env = AgentRun.jllmEnv(s, p);
        assertEquals("k", env.get("ANTHROPIC_API_KEY"));
        assertEquals("/usr/bin", env.get("PATH"));
    }
}
