package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.FakeDocker;
import org.kendar.llm.evalrunner.docker.Jre;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One instance in a container, jllm and opencode, against {@link FakeDocker}: the files, the commands, the outputs. */
class SweContainerTest {

    @TempDir
    Path tmp;
    private Path state;
    private DockerCli docker;

    @BeforeEach
    void setUp() throws IOException {
        state = Files.createDirectories(tmp.resolve("docker"));
        Files.writeString(state.resolve("info.json"), "{\"Architecture\":\"x86_64\",\"NCPU\":4,\"MemTotal\":17179869184}");
        Files.createDirectories(state.resolve("images"));
        Files.writeString(state.resolve("images").resolve("swebench_sweb.eval.x86_64.o_1776_r-1_latest"), "");
        // git in the container: a clean history at "base", and a patch
        Files.writeString(state.resolve("rules.json"), """
                [{"match":"_proxy/finish","rc":0,
                  "files":{"/jllm/proxy/out/summary.json":"{\\"forwarded\\":1,\\"calls\\":1,\\"input\\":6}",
                           "/jllm/proxy/out/calls.jsonl":"{}"}},
                 {"match":"rev-parse HEAD","out":"base\\n"},
                 {"match":"rev-list","out":"base\\n"},
                 {"match":"diff --cached","out":"diff --git a/x.py b/x.py\\n+fix\\n"},
                 {"match":"jllm-cli.jar --trust-project","out":"cli out","err":"cli err","rc":0,
                  "files":{"/jllm/out/result.json":"{\\"outcome\\":\\"completed\\",\\"turns\\":3,\\"usage\\":{\\"input\\":7}}"}},
                 {"match":"opencode run","rc":0,
                  "files":{"/jllm/out/opencode-events.jsonl":"{\\"part\\":{\\"type\\":\\"step-finish\\",\\"tokens\\":{\\"input\\":5}}}\\n"}}]
                """);
        docker = FakeDocker.cli(state);
    }

    private static Instance inst() {
        ObjectNode raw = JsonNodeFactory.instance.objectNode();
        raw.put("repo", "o/r").put("instance_id", "o__r-1").put("base_commit", "base").put("problem_statement", "Fix it \"now\"\n")
                .put("patch", "diff --git a/x.py b/x.py\n");
        return Instance.of(raw);
    }

    private List<JsonNode> calls() throws IOException {
        List<JsonNode> out = new ArrayList<>();
        for (String line : Files.readAllLines(state.resolve("log.jsonl"))) {
            out.add(PyJson.MAPPER.readTree(line));
        }
        return out;
    }

    private Path jar() throws IOException {
        Path jar = tmp.resolve("jllm-cli.jar");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(jar))) {
            z.putNextEntry(new ZipEntry(Profile.SYSTEM_PROMPT_RESOURCE));
            z.write("You are jllm.".getBytes(StandardCharsets.UTF_8));
        }
        return jar;
    }

    @Test
    void jllmRunInTheContainer() throws Exception {
        Path settings = Files.writeString(tmp.resolve("settings.json"), "{}");
        Path gz = Files.write(tmp.resolve("jre.tar.gz"), new byte[]{1, 2, 3});
        SweRunner.Env env = new SweRunner.Env(jar(), settings, docker, new Jre(gz, "sha", Jre.VERSION), Map.of(), System.getenv(), true,
                null, null);
        Path trial = tmp.resolve("results/swe/run1/trial-1");
        SweRunner.Attempt a = SweRunner.runInstance(inst(), 1, RunSpec.of(List.of("o__r-1"), "gold"), env, trial, Map.of("input", 1.0));

        assertEquals("completed", a.result().outcome(), a.result().error());
        assertEquals(3, a.result().turns());
        assertEquals(0.0, a.result().costUsd(), 1e-12); // no proxy (fake): the CLI's own cost, priced by the CLI (--pricing below)
        assertEquals("diff --git a/x.py b/x.py\n+fix\n", a.prediction().patch());
        assertEquals(1, a.patchFiles());
        Path inst = trial.resolve("instances/o__r-1");
        assertEquals("cli out\n--- stderr ---\ncli err", Files.readString(inst.resolve("cli-output.txt")));
        assertTrue(Files.readString(inst.resolve("jllm-result.json")).contains("\"turns\":3"));

        Path fs = state.resolve("containers");
        assertFalse(Files.exists(fs.resolve("jllm-swe-run1-t1-o__r-1")), "the container is removed");
        List<JsonNode> calls = calls();
        List<String> commands = calls.stream().map(c -> c.get("args").get(0).asText() + " " + c.get("args").get(1).asText()).toList();
        assertTrue(commands.contains("rmi swebench/sweb.eval.x86_64.o_1776_r-1:latest"), "pruned after the agent: " + commands);
        List<String> scripts = new ArrayList<>();
        for (JsonNode c : calls) {
            if ("exec".equals(c.get("args").get(0).asText())) {
                scripts.add(c.get("args").get(c.get("args").size() - 1).asText());
            }
        }
        assertTrue(scripts.stream().anyMatch(s -> s.contains("tar -xzf /jllm/jre.tar.gz -C /jllm/jre --strip-components=1")),
                scripts.toString());
        String cli = scripts.stream().filter(s -> s.contains("jllm-cli.jar --trust-project")).findFirst().orElseThrow();
        assertTrue(cli.contains("p=\"$(cat /jllm/prompt.txt; printf x)\"; p=\"${p%x}\"; exec /jllm/jre/bin/java -Xmx1g"), cli);
        assertTrue(cli.contains("--settings /jllm/settings.json --max-turns 150 --timeout 1800 --json-result /jllm/out/result.json"
                + " --provider fake --pricing.input-per-million 1.0 --prompt \"$p\""), cli);
        assertFalse(cli.contains("cannedlist"), "the prompt is a file, not an argument");
        assertTrue(scripts.stream().anyMatch(s -> s.contains("git -c safe.directory='*' -C /testbed gc --prune=now --quiet")));
        assertTrue(scripts.stream().anyMatch(s -> s.contains("git -c safe.directory='*' -C /testbed diff --cached --binary base -- . ':(exclude,glob).jllm/**'")),
                scripts.toString());
    }

    @Test
    void aBrokenHistoryIsASetupFailure() throws Exception {
        Files.writeString(state.resolve("rules.json"), "[{\"match\":\"rev-list --all\",\"out\":\"base\\nfuture\\n\"},"
                + "{\"match\":\"rev-list HEAD\",\"out\":\"base\\n\"},{\"match\":\"rev-parse HEAD\",\"out\":\"base\\n\"}]");
        SweRunner.Env env = new SweRunner.Env(jar(), Files.writeString(tmp.resolve("s.json"), "{}"), docker,
                new Jre(Files.write(tmp.resolve("j.tgz"), new byte[1]), "sha", Jre.VERSION), Map.of(), System.getenv(), false, null, null);
        Path trial = tmp.resolve("results/swe/run2/trial-1");
        SweRunner.Attempt a = SweRunner.runInstance(inst(), 1, RunSpec.of(List.of("o__r-1"), "noop"), env, trial, Map.of());
        assertEquals("setup_failed", a.result().outcome());
        assertEquals("history not clean: 1 commit(s) reachable that HEAD does not contain", a.result().error());
        assertTrue(Files.isRegularFile(trial.resolve("instances/o__r-1/setup-error.txt")));
    }

    @Test
    void openCodeRunInTheContainer() throws Exception {
        Path archive = Files.write(tmp.resolve("opencode-latest-download-linux-x64.tar.gz"), new byte[]{9});
        Path bundle = Files.write(tmp.resolve("mini.tar.gz"), new byte[]{8});
        SweRunner.Env env = new SweRunner.Env(null, null, docker, null, Map.of("OPENAI_API_KEY", "k3y"), System.getenv(), false,
                archive, bundle);
        RunSpec spec = new RunSpec(List.of("o__r-1"), RunSpec.DEFAULT_DATASET, RunSpec.DEFAULT_SPLIT, 1, "llamacpp", "qwen",
                "http://h/v1", "high", 50, 60, null, null, null, "container", RunSpec.DEFAULT_SOURCE, null, "open", "4g", 2.0, "1g", null,
                null, List.of(), "opencode", "latest/download", 1000, 100000, 1.0, 100000, "unknown", "unknown", "unknown");
        Path trial = tmp.resolve("results/swe/run3/trial-1");
        SweRunner.Attempt a = SweRunner.runInstance(inst(), 1, spec, env, trial, Map.of());

        assertEquals("completed", a.result().outcome(), a.result().error());
        assertEquals("diff --git a/x.py b/x.py\n+fix\n", a.prediction().patch());
        assertEquals(5, a.own().usage().input(), "the agent's own figures, from its events");
        assertEquals(6, a.result().usage().input(), "the proxy's figures");
        Path inst = trial.resolve("instances/o__r-1");
        assertTrue(Files.readString(inst.resolve("opencode-events.jsonl")).contains("step-finish"));
        JsonNode exec = calls().stream().filter(c -> "exec".equals(c.get("args").get(0).asText())
                && c.get("args").get(c.get("args").size() - 1).asText().contains("opencode run")).findFirst().orElseThrow();
        assertEquals("k3y", exec.get("env").get("OPENCODE_ENDPOINT_KEY").asText());
        assertFalse(exec.get("args").toString().contains("k3y"));
    }
}
