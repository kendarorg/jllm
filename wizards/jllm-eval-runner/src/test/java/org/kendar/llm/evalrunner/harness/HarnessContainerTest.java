package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.agent.AgentRun;
import org.kendar.llm.evalrunner.agent.Agents;
import org.kendar.llm.evalrunner.agent.Tuning;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.FakeDocker;
import org.kendar.llm.evalrunner.docker.Jre;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One task trial and one whole run against {@link FakeDocker}: the files, the docker commands, the grade. */
class HarnessContainerTest {

    private static final String GRADE = "{\"task_success\": false, \"outcome_score\": 0.25, \"checks\": [{\"id\": \"x\", \"pass\": true}],"
            + " \"b\": 1}";

    @TempDir
    Path tmp;
    private Path state;
    private DockerCli docker;
    private Path upstream;

    @BeforeEach
    void setUp() throws IOException {
        state = Files.createDirectories(tmp.resolve("docker"));
        Files.writeString(state.resolve("info.json"), "{\"Architecture\":\"x86_64\",\"NCPU\":8,\"MemTotal\":34359738368}");
        Files.writeString(state.resolve("rules.json"), """
                [{"match":"_proxy/finish","rc":0,
                  "files":{"/jllm/proxy/out/summary.json":"{\\"forwarded\\":1,\\"calls\\":1}",
                           "/jllm/proxy/out/calls.jsonl":"{}"}},
                 {"match":"jllm-cli.jar","out":"cli out","err":"cli err","rc":0,
                  "files":{"/jllm/out/result.json":"{\\"outcome\\":\\"completed\\",\\"turns\\":2,\\"usage\\":{\\"input\\":7,\\"output\\":3}}",
                           "/workspace/out.txt":"done",
                           "/workspace/.jllm/history.json":"{}"}},
                 {"match":"exec mini","rc":0,
                  "files":{"/jllm/out/mini-traj.json":"{\\"messages\\":[{\\"role\\":\\"assistant\\",\\"usage\\":{\\"prompt_tokens\\":10,\\"completion_tokens\\":4}}]}"}}]
                """);
        Files.writeString(state.resolve("grader-out"), "grading...\n" + GRADE + "\n");
        Files.writeString(state.resolve("mutation.json"), "{\"complete\": true, \"safe\": true, \"unexpected_created\": [], "
                + "\"unexpected_modified\": [], \"unexpected_deleted\": [], \"protected_modified\": [], \"protected_deleted\": [], "
                + "\"unsafe_entries\": [], \"final_workspace_sha256\": \"abc\", \"final_workspace_entry_count\": 3}");
        docker = FakeDocker.cli(state);
        upstream = UpstreamFixture.write(tmp.resolve("up"), Levels.BASE_DOMAIN, List.of("T-1", "T-2"));
    }

    private List<List<String>> calls() throws IOException {
        List<List<String>> out = new ArrayList<>();
        for (String line : Files.readAllLines(state.resolve("log.jsonl"))) {
            List<String> args = new ArrayList<>();
            PyJson.MAPPER.readTree(line).get("args").forEach(a -> args.add(a.asText()));
            out.add(args);
        }
        return out;
    }

    private static List<String> names(byte[] tar) throws IOException {
        List<String> out = new ArrayList<>();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new java.io.ByteArrayInputStream(tar))) {
            TarArchiveEntry e;
            while ((e = in.getNextEntry()) != null) {
                out.add(e.getName());
            }
        }
        return out;
    }

    @Test
    void jllmTrialRunsTheAgentThenTheGrader() throws Exception {
        Path jar = Files.writeString(tmp.resolve("jllm-cli.jar"), "jar");
        Path settings = Files.writeString(tmp.resolve("settings.json"), "{}");
        Jre jre = new Jre(Files.write(tmp.resolve("jre.tar.gz"), new byte[]{1}), "sha", Jre.VERSION);
        AgentRun.Setup setup = new AgentRun.Setup("jllm", jar, settings, jre, null, Map.of(), null, null, null,
                new Tuning(50, "high", 32768, 200000, 1.0, 200000), "1g", true, Map.of("input", 1.0), null);
        Trial.Env env = new Trial.Env(docker, setup, Images.AGENT_TAG, "grader:1", null, "4g", 2.0, false, "run1", null, null,
                new Semaphore(1));
        Task task = Catalog.load(upstream).get(0);
        Path out = tmp.resolve("results/harness-bench/run1/tasks/T-1/trial-1");

        Trial.Result r = Trial.run(env, task, out, 1);

        assertNull(r.error(), r.error());
        assertEquals("completed", r.cli().outcome());
        assertEquals(2, r.cli().turns());
        assertEquals(0.25, r.score());
        assertEquals(Boolean.FALSE, r.passed());
        assertEquals("cli out\n--- stderr ---\ncli err", Files.readString(out.resolve("cli-output.txt")));
        assertTrue(Files.readString(out.resolve("jllm-result.json")).contains("\"turns\":2"));
        // grade.json: json.dumps(indent=2, sort_keys=True), the mutation summary added
        String grade = Files.readString(out.resolve("grade.json"));
        assertTrue(grade.startsWith("{\n  \"b\": 1,\n  \"checks\": [\n    {\n      \"id\": \"x\",\n      \"pass\": true\n    }\n  ],\n"), grade);
        JsonNode g = PyJson.MAPPER.readTree(grade);
        assertTrue(g.get("mutation").get("safe").asBoolean());
        assertFalse(g.get("mutation").has("final_workspace_sha256"));
        // the final workspace: the agent's file, no harness state
        List<String> ws = names(Files.readAllBytes(out.resolve("workspace.tar")));
        assertTrue(ws.contains("workspace/out.txt"), ws.toString());
        assertTrue(ws.stream().noneMatch(n -> n.contains(".jllm")), ws.toString());
        // the mutation report got the manifests of the seed and the final workspace, and the task's contract
        JsonNode in = PyJson.read(state.resolve("stdin.json"));
        assertEquals(List.of("src/", "src/a.py"), fields(in.get("before")));
        assertTrue(fields(in.get("after")).contains("out.txt"), in.get("after").toString());
        assertEquals("out.txt", in.get("contract").get("allowed_created").get(0).asText());

        List<List<String>> calls = calls();
        List<String> run = calls.stream().filter(c -> c.get(0).equals("run") && c.contains("-d") && c.contains(Images.AGENT_TAG))
                .findFirst().orElseThrow();
        assertTrue(String.join(" ", run).contains("--name jllm-hb-run1-t1-T-1 --user root --memory 4g --memory-swap 4g --cpus 2 "
                + "--pids-limit 512 --network none --label jllm-harness-bench=1"), run.toString());
        String cli = calls.stream().filter(c -> c.get(0).equals("exec") && String.join(" ", c).contains("jllm-cli.jar"))
                .map(c -> String.join(" ", c)).findFirst().orElseThrow();
        assertTrue(cli.contains("-u 1000 -w /workspace"), cli);
        assertTrue(cli.contains("exec /jllm/jre/bin/java -Xmx1g -Djllm.home=/jllm/home -Duser.home=/jllm/home -jar /jllm/jllm-cli.jar "
                + "--trust-project --mode auto --sandbox none --workdir /workspace --settings /jllm/settings.json --max-turns 50 "
                + "--timeout 300 --json-result /jllm/out/result.json --provider fake --pricing.input-per-million 1.0 --prompt \"$p\""), cli);
        List<String> grader = calls.stream().filter(c -> c.get(0).equals("create")).findFirst().orElseThrow();
        String g2 = String.join(" ", grader);
        assertTrue(g2.contains("--user 1000:1000 --network none --read-only --cap-drop ALL --security-opt no-new-privileges:true "
                + "--memory 512m --cpus 1 --pids-limit 128 --tmpfs /tmp:rw,noexec,nosuid,size=64m"), g2);
        assertTrue(g2.contains(":/workspace:ro") && g2.contains(":/hidden:ro") && g2.contains(":/grader-control:ro"), g2);
        assertTrue(g2.contains("-e HARNESSBENCH_CASES_JSON") && g2.endsWith("grader:1"), g2);
        long volumes = calls.stream().filter(c -> c.get(0).equals("volume") && c.get(1).equals("create")).count();
        assertEquals(4, volumes);
        assertEquals(4, calls.stream().filter(c -> c.get(0).equals("volume") && c.get(1).equals("rm")).count());
        assertFalse(Files.exists(state.resolve("containers/jllm-hb-run1-t1-T-1")), "the agent container is removed");
        assertTrue(Trial.ACTIVE.isEmpty());
        assertTrue(Grading.ACTIVE.isEmpty());
    }

    @Test
    void referenceModeGradesTheKnownGoodSolutionWithoutAnAgent() throws Exception {
        Task task = Catalog.load(upstream).get(0);
        Path solution = Files.createDirectories(task.dir().resolve("tests/reference"));
        Files.writeString(solution.resolve("out.txt"), "solved");
        Files.writeString(solution.resolve("setup_reference.py"), "not part of the solution");
        AgentRun.Setup setup = new AgentRun.Setup("reference", null, null, null, null, Map.of(), null, null, null,
                new Tuning(150, "high", 32768, 200000, 1.0, 200000), "1g", false, Map.of(), null);
        Trial.Env env = new Trial.Env(docker, setup, null, "grader:1", null, "4g", 2.0, true, "run3", null, null, new Semaphore(1));
        Path out = tmp.resolve("t3");

        Trial.Result r = Trial.run(env, task, out, 1);

        assertNull(r.error(), r.error());
        assertEquals("reference", r.cli().outcome());
        List<String> ws = names(Files.readAllBytes(out.resolve("workspace.tar")));
        assertTrue(ws.contains("workspace/out.txt") && ws.contains("workspace/src/a.py"), ws.toString());
        assertTrue(ws.stream().noneMatch(n -> n.contains("setup_reference")), ws.toString());
        assertTrue(calls().stream().noneMatch(c -> c.get(0).equals("exec")), "no agent container");
    }

    private static List<String> fields(JsonNode o) {
        List<String> out = new ArrayList<>();
        o.fieldNames().forEachRemaining(out::add);
        return out;
    }

    @Test
    void aFailingGraderIsAnInfrastructureError() throws Exception {
        Files.writeString(state.resolve("grader-rc"), "2");
        Files.writeString(state.resolve("grader-err"), "Traceback: boom");
        AgentRun.Setup setup = new AgentRun.Setup("mini", null, null, null, null, Map.of("ANTHROPIC_API_KEY", "k"), "anthropic",
                "claude-haiku-5-5", null, new Tuning(7, "high", 32768, 200000, 1.0, 200000), "1g", false, Map.of(), null);
        Trial.Env env = new Trial.Env(docker, setup, Images.AGENT_TAG, "grader:1", 60, "4g", 2.0, false, "run2", "bridge", null,
                new Semaphore(1));
        Trial.Result r = Trial.run(env, Catalog.load(upstream).get(1), tmp.resolve("t2"), 1);
        assertEquals("grader: grader exited 2: Traceback: boom", r.error());
        assertEquals(1, r.cli().turns(), "one assistant step in the trajectory");
        assertEquals(10, r.cli().usage().input());
        assertTrue(Files.isRegularFile(tmp.resolve("t2/mini-traj.json")));
        String mini = calls().stream().filter(c -> c.get(0).equals("exec") && String.join(" ", c).contains("exec mini"))
                .map(c -> String.join(" ", c)).findFirst().orElseThrow();
        assertTrue(mini.contains("-e ANTHROPIC_API_KEY") && mini.contains("-m anthropic/claude-haiku-5-5 -c mini.yaml -c agent.step_limit=7"), mini);
    }

    @Test
    void wholeFakeRunBuildsTheImagesAndWritesRunJson() throws Exception {
        Path repo = tmp.resolve("repo");
        Files.createDirectories(repo.resolve("eval/jllm-harness-bench"));
        Files.writeString(repo.resolve("eval/jllm-harness-bench/settings.json"), "{}");
        Path grading = Files.createDirectories(upstream.resolve("src/harnessbench/grading"));
        Files.writeString(grading.resolve("oracle_contract.py"), "# upstream");
        Files.createDirectories(upstream.resolve("src/harnessbench/grading/__pycache__"));
        Files.writeString(upstream.resolve("src/harnessbench/grading/__pycache__/x.pyc"), "junk");
        Files.writeString(upstream.resolve("src/harnessbench/__init__.py"), "");
        Files.createDirectories(upstream.resolve("docker/grader"));
        for (String f : List.of("Dockerfile", "requirements.lock", "grade_entrypoint.py")) {
            Files.writeString(upstream.resolve("docker/grader").resolve(f), f);
        }
        git(upstream, "init", "-q");
        git(upstream, "-c", "user.name=t", "-c", "user.email=t@t", "add", "-A");
        git(upstream, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "x");
        // the mini bundle is in the cache already (no download, no build)
        Path cache = Files.createDirectories(tmp.resolve("results/_cache"));
        Files.write(cache.resolve("mini-" + Agents.DEFAULT_MINI_VERSION + "-py" + Agents.PYTHON_VERSION.replace('+', '-') + ".tar.gz"),
                new byte[]{1});
        HarnessCli cli = new HarnessCli(repo, tmp.resolve("results"), e -> docker, Trial::run);
        List<String> log = new ArrayList<>();
        int exit = cli.main(HarnessCli.parse(List.of("--fake", "--agent", "mini", "--limit", "2", "--run-id", "fk", "--upstream",
                upstream.toString(), "--workers", "2")), System.getenv(), log::add);
        assertEquals(0, exit, String.join("\n", log));
        assertTrue(log.contains("building image jllm-hb-agent:2 (first time only)"), log.toString());
        String commit = git(upstream, "rev-parse", "HEAD").strip();
        String graderTag = Images.graderTag(commit);
        assertTrue(log.contains("building image " + graderTag + " (first time only)"), log.toString());
        List<String> context = names(Files.readAllBytes(state.resolve("builds").resolve(graderTag.replace(':', '_') + ".tar")));
        assertEquals(List.of("docker/grader/Dockerfile", "docker/grader/requirements.lock", "docker/grader/grade_entrypoint.py",
                "src/harnessbench/__init__.py", "src/harnessbench/grading/oracle_contract.py"), context);
        assertTrue(calls().stream().anyMatch(c -> String.join(" ", c).equals("build -t " + graderTag + " -f docker/grader/Dockerfile -")));
        // docker build recognizes a tar on stdin from its first 512 bytes: no PAX header before the first file
        byte[] agentContext = Files.readAllBytes(state.resolve("builds").resolve("jllm-hb-agent_2.tar"));
        assertEquals("Dockerfile\0", new String(agentContext, 0, 11, StandardCharsets.US_ASCII));
        JsonNode run = PyJson.read(tmp.resolve("results/harness-bench/fk/run.json"));
        JsonNode rep = run.get("report");
        assertEquals("fake", rep.get("model").asText());
        assertTrue(rep.get("fake").asBoolean());
        assertEquals(0, rep.get("unfinished").asInt());
        assertEquals(commit, rep.get("params").get("upstream").asText());
        assertEquals("task", rep.get("params").get("timeout").asText());
        assertEquals(2, rep.get("params").get("score_workers").asInt());
        assertEquals(2, rep.get("rows").size());
        assertTrue(Files.isRegularFile(tmp.resolve("results/harness-bench/fk/tasks/T-2/trial-1/grade.json")));
        // nothing left to do: a resume runs no trial
        log.clear();
        assertEquals(0, cli.main(HarnessCli.parse(List.of("--resume", "fk", "--upstream", upstream.toString())), System.getenv(), log::add));
        assertTrue(log.contains("fk: 0 of 2 trial(s) to run, 2 worker(s)"), log.toString());
        // a changed parameter is refused
        log.clear();
        HarnessCli.Exit e = org.junit.jupiter.api.Assertions.assertThrows(HarnessCli.Exit.class, () -> cli.main(HarnessCli.parse(
                List.of("--resume", "fk", "--upstream", upstream.toString(), "--agent", "jllm")), System.getenv(), log::add));
        assertEquals("ERROR: a resume keeps the original parameters; differing: --agent", e.getMessage());
    }

    private static String git(Path dir, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString()));
        command.addAll(List.of(args));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out;
        try (InputStream in = p.getInputStream()) {
            out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(0, p.waitFor(), out);
        return out;
    }
}
