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
                [{"match":"rev-parse HEAD","out":"base\\n"},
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
        SweRunner.Env env = new SweRunner.Env(jar(), settings, docker, new Jre(gz, "sha", Jre.VERSION), Map.of(), System.getenv(), true);
        Path trial = tmp.resolve("results/swe/run1/trial-1");
        SweRunner.Attempt a = SweRunner.runInstance(inst(), 1, RunSpec.of(List.of("o__r-1"), "gold"), env, trial, Map.of("input", 1.0));

        assertEquals("completed", a.result().outcome(), a.result().error());
        assertEquals(3, a.result().turns());
        assertEquals(7e-6, a.result().costUsd(), 1e-12); // priced from PRICE_INPUT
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
        assertTrue(scripts.get(0).contains("tar -xzf /jllm/jre.tar.gz -C /jllm/jre --strip-components=1"), scripts.get(0));
        String cli = scripts.stream().filter(s -> s.contains("jllm-cli.jar --trust-project")).findFirst().orElseThrow();
        assertTrue(cli.contains("p=\"$(cat /jllm/prompt.txt; printf x)\"; p=\"${p%x}\"; exec /jllm/jre/bin/java -Xmx1g"), cli);
        assertTrue(cli.contains("--provider fake --settings /jllm/settings.json --pricing.input-per-million 1.0 --max-turns 150"
                + " --timeout 1800 --json-result /jllm/out/result.json --prompt \"$p\""), cli);
        assertFalse(cli.contains("cannedlist"), "the prompt is a file, not an argument");
        assertTrue(scripts.stream().anyMatch(s -> s.contains("git -C /testbed gc --prune=now --quiet")));
        assertTrue(scripts.stream().anyMatch(s -> s.contains("git -C /testbed diff --cached --binary base -- . ':(exclude,glob).jllm/**'")),
                scripts.toString());
    }

    @Test
    void aBrokenHistoryIsASetupFailure() throws Exception {
        Files.writeString(state.resolve("rules.json"), "[{\"match\":\"rev-list --all\",\"out\":\"base\\nfuture\\n\"},"
                + "{\"match\":\"rev-list HEAD\",\"out\":\"base\\n\"},{\"match\":\"rev-parse HEAD\",\"out\":\"base\\n\"}]");
        SweRunner.Env env = new SweRunner.Env(jar(), Files.writeString(tmp.resolve("s.json"), "{}"), docker,
                new Jre(Files.write(tmp.resolve("j.tgz"), new byte[1]), "sha", Jre.VERSION), Map.of(), System.getenv(), false);
        Path trial = tmp.resolve("results/swe/run2/trial-1");
        SweRunner.Attempt a = SweRunner.runInstance(inst(), 1, RunSpec.of(List.of("o__r-1"), "noop"), env, trial, Map.of());
        assertEquals("setup_failed", a.result().outcome());
        assertEquals("history not clean: 1 commit(s) reachable that HEAD does not contain", a.result().error());
        assertTrue(Files.isRegularFile(trial.resolve("instances/o__r-1/setup-error.txt")));
    }

    @Test
    void openCodeBatchWritesPredictionsTokensAndTheRunFile() throws Exception {
        Path cache = Files.createDirectories(tmp.resolve("cache"));
        Files.write(cache.resolve("opencode-latest-download-linux-x64.tar.gz"), new byte[]{9});
        Path out = tmp.resolve("results/opencode/20261217-100000/batch-01");
        Files.createDirectories(out);
        OpenCode.Spec spec = new OpenCode.Spec("qwen", "http://h/v1", 1000, 100, 60, "4g", 2.0, "bridge", "latest/download", 50);
        List<String> log = new ArrayList<>();
        ObjectNode preds = OpenCode.runBatch(docker, spec, List.of(inst()), out, "k3y", 1, cache, log::add);
        assertEquals("diff --git a/x.py b/x.py\n+fix\n", preds.get("o__r-1").get("model_patch").asText());
        assertEquals("completed", preds.get("o__r-1").get("outcome").asText());
        assertEquals("{\"input\": 5, \"output\": 0, \"reasoning\": 0, \"cache_read\": 0, \"cache_creation\": 0, \"steps\": 1}",
                Files.readString(out.resolve("o__r-1/tokens.json")));
        JsonNode run = PyJson.read(out.resolve("run.json"));
        assertEquals("opencode", run.get("agent").asText());
        assertEquals(64, run.get("opencode_sha256").asText().length());
        assertEquals("o__r-1: completed (30 B patch)", log.get(0));
        JsonNode exec = calls().stream().filter(c -> "exec".equals(c.get("args").get(0).asText())
                && c.get("args").get(c.get("args").size() - 1).asText().contains("opencode run")).findFirst().orElseThrow();
        assertEquals("k3y", exec.get("env").get(OpenCode.KEY_ENV).asText());
        assertFalse(exec.get("args").toString().contains("k3y"));
        // a second run skips what is in preds.json
        int before = calls().size();
        OpenCode.runBatch(docker, spec, List.of(inst()), out, "k3y", 1, cache, log::add);
        assertEquals(before + 1, calls().size()); // docker info only
    }
}
