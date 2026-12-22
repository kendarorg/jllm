package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.report.PyJson;
import org.kendar.llm.evalrunner.report.TaskRow;
import org.kendar.llm.evalrunner.run.JllmResult;
import org.kendar.llm.evalrunner.run.Limits;
import org.kendar.llm.evalrunner.run.RunBudget;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Selection, task files, size, resume and exit-code rules of a run. No network, Docker or LLM. */
class HarnessTest {

    @TempDir
    Path tmp;

    private static Task task(String id, String domain, String extraYaml) throws IOException {
        JsonNode meta = Catalog.YAML.readTree("outcome_test: tests/test_outcome.py\nprompt_file: instruction.md\n" + extraYaml);
        return new Task(id, "", domain, "easy", Path.of("nonexistent", id), meta);
    }

    private static final String SE = Levels.BASE_DOMAIN;

    private static List<Task> tasks() throws IOException {
        return List.of(task("b", SE, ""), task("a", SE, ""), task("c", "Finance", ""),
                task("d", SE, "hooks_module: x\n"), task("e", SE, "semantic_judge: {a: 1}\n"),
                task("f", "Finance", "required_artifacts: [out/chart.PNG]\n"), task("g", "Research", ""));
    }

    private static List<String> ids(List<Task> tasks) {
        return tasks.stream().map(Task::taskId).toList();
    }

    @Test
    void everyTaskIsInOneLevelOrLeftOut() throws IOException {
        Map<String, String> got = new java.util.LinkedHashMap<>();
        tasks().forEach(t -> got.put(t.taskId(), t.level() == null ? "out: " + t.leftOut() : t.level()));
        assertEquals(Map.of("a", "base", "b", "base", "c", "lev1", "d", "lev2", "e", "out: semantic judge",
                "f", "out: images, video or sound (png)", "g", "lev1"), got);
    }

    @Test
    void selectionJoinsTheLevelsSortedById() throws IOException {
        assertEquals(List.of("a", "b"), ids(Catalog.select(tasks(), List.of("base"), List.of(), null)));
        assertEquals(List.of("a"), ids(Catalog.select(tasks(), List.of("base"), List.of(), 1)));
        assertEquals(List.of("c", "g"), ids(Catalog.select(tasks(), List.of("lev1"), List.of(), null)));
        assertEquals(List.of("a", "b", "c", "g"), ids(Catalog.select(tasks(), List.of("base", "lev1"), List.of(), null)));
        assertEquals(List.of("a", "b", "c"), ids(Catalog.select(tasks(), List.of("base", "lev1"), List.of(), 3)));
    }

    @Test
    void idsErrors() throws IOException {
        assertEquals(List.of("b"), ids(Catalog.select(tasks(), List.of("base"), List.of("b"), null)));
        assertEquals(List.of("g", "a"), ids(Catalog.select(tasks(), List.of("base", "lev1"), List.of("g", "a"), null)));
        for (String bad : List.of("c", "zz", "d", "e", "f")) {
            assertThrows(IllegalArgumentException.class, () -> Catalog.select(tasks(), List.of("base"), List.of(bad), null), bad);
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Catalog.select(tasks(), List.of("base"), List.of("c"), null));
        assertEquals("not in the requested levels base: c is in lev1", e.getMessage());
    }

    @Test
    void levelsAreOrderedAndLev2IsNotRunnableYet() {
        assertEquals(List.of("base"), Levels.of(List.of()));
        assertEquals(List.of("base", "lev1"), Levels.of(List.of("lev1", "base", "lev1")));
        assertEquals("base + lev1", Levels.label(Levels.of(List.of("lev1", "base"))));
        assertThrows(IllegalArgumentException.class, () -> Levels.of(List.of("lev3")));
        assertThrows(IllegalArgumentException.class, () -> Levels.of(List.of("lev2")));
        assertThrows(IllegalArgumentException.class, () -> Levels.of(List.of("all")));
    }

    @Test
    void catalogPromptCasesAndSeed() throws IOException {
        Path up = UpstreamFixture.write(tmp.resolve("up"), SE, List.of("T-1"));
        List<Task> all = Catalog.load(up);
        Task t = all.get(0);
        assertEquals("Title, of T-1", t.title());
        assertEquals(300, t.timeoutSec());
        assertEquals(List.of("out.txt"), t.requiredArtifacts());
        assertEquals("{\"cases\":[{\"id\":\"c1\",\"weight\":1.0,\"text\":\"é\"}]}", t.casesJson());
        String prompt = t.prompt();
        assertTrue(prompt.startsWith("Write /workspace/out.txt.\n\n---\n\n## Enforced workspace change contract\n"), prompt);
        assertTrue(prompt.contains("- Create: `out.txt`\n- Modify: none\n- Delete: none\n"), prompt);
        ObjectNode m = Tars.manifest(Tars.dirTar(t.seedDir(), "workspace"), "workspace");
        assertEquals(List.of("src/", "src/a.py"), iterator(m));
        assertEquals(6, m.get("src/a.py").get("size").asInt());
        assertEquals(List.of("T-1"), Catalog.ids(up, List.of("base"), List.of(), null));
        assertEquals("base", t.level());
    }

    @Test
    void thePromptHasTheChangeContractOnlyWhenTheTaskDeclaresOne() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("plain"));
        Files.writeString(dir.resolve("instruction.md"), "Do it in $WORKSPACE.\n");
        Task plain = new Task("p", "", "d", "easy", dir, Catalog.YAML.readTree("prompt_file: instruction.md\n"));
        assertEquals("Do it in /workspace.\n", plain.prompt());
    }

    @Test
    void theReferenceIsLaidOverTheSeedWithoutItsSetupScript() throws IOException {
        Path seed = Files.createDirectories(tmp.resolve("seed/repo")).getParent();
        Files.writeString(seed.resolve("repo/a.py"), "broken");
        Files.writeString(seed.resolve("repo/keep.txt"), "kept");
        Path ref = Files.createDirectories(tmp.resolve("ref/repo")).getParent();
        Files.writeString(ref.resolve("repo/a.py"), "fixed!!");
        Files.writeString(ref.resolve("setup_reference.py"), "nope");
        ObjectNode m = Tars.manifest(Tars.overlayTar(seed, ref, "workspace"), "workspace");
        assertEquals(List.of("repo/", "repo/a.py", "repo/keep.txt"), iterator(m));
        assertEquals(7, m.get("repo/a.py").get("size").asInt());
    }

    @Test
    void aProxyLogThatDoesNotMatchIsReported() throws IOException {
        JsonNode summary = PyJson.MAPPER.readTree("{\"forwarded\": 2}");
        String two = "{\"path\": \"a\"}\n{\"path\": \"b\"}\n{\"refused\": true}\n";
        assertEquals(null, ModelProxy.mismatch(summary, two));
        assertEquals("proxy: 1 calls recorded, 2 forwarded", ModelProxy.mismatch(summary, "{\"path\": \"a\"}\n"));
    }

    @Test
    void theProxyKeepsThePathOfTheEndpoint() {
        assertEquals("http://127.0.0.1:8787", ModelProxy.harnessUrl(ModelProxy.upstream("anthropic", null)));
        assertEquals("http://127.0.0.1:8787/v1", ModelProxy.harnessUrl(ModelProxy.upstream("llamacpp", "http://gpu:8080/v1/")));
        assertThrows(IllegalArgumentException.class, () -> ModelProxy.upstream("gemini", null));
    }

    private static List<String> iterator(ObjectNode m) {
        List<String> out = new ArrayList<>();
        m.fieldNames().forEachRemaining(out::add);
        return out;
    }

    @Test
    void harnessStateIsDroppedFromTheFinalWorkspace() throws IOException {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Files.createDirectories(ws.resolve(".jllm/history"));
        Files.writeString(ws.resolve(".jllm/history/h.json"), "{}");
        Files.writeString(ws.resolve(".jllmrc"), "kept");
        byte[] tar = Tars.dropHarnessState(Tars.dirTar(ws, "workspace"));
        assertEquals(List.of(".jllmrc"), iterator(Tars.manifest(tar, "workspace")));
    }

    private static HarnessCli.Options opts(String... args) {
        List<String> all = new ArrayList<>(List.of("--provider", "p", "--model", "m"));
        all.addAll(List.of(args));
        return HarnessCli.parse(all);
    }

    private static List<Task> catalog() throws IOException {
        List<Task> out = new ArrayList<>();
        for (int k = 1; k <= 7; k++) {
            out.add(task("A-" + k, k <= 5 ? SE : "Finance", ""));
        }
        return out;
    }

    private static List<String> taskIds(ObjectNode spec) {
        List<String> out = new ArrayList<>();
        spec.get("task_ids").forEach(x -> out.add(x.asText()));
        return out;
    }

    @Test
    void newSpecTakesTheIdsOrTheFirstN() throws IOException {
        assertEquals(List.of("A-2", "A-5"), taskIds(HarnessCli.newSpec(opts("--id", "A-2", "--id", "A-5"), catalog())));
        assertEquals(List.of("A-1", "A-2", "A-3"), taskIds(HarnessCli.newSpec(opts("--limit", "3"), catalog())));
        assertEquals(5, taskIds(HarnessCli.newSpec(opts("--limit", "30"), catalog())).size());
        assertEquals(List.of("A-6", "A-7"), taskIds(HarnessCli.newSpec(opts("--limit", "30", "--level", "lev1"), catalog())));
        assertEquals(7, taskIds(HarnessCli.newSpec(opts("--limit", "30", "--level", "lev1", "--level", "base"), catalog())).size());
        ObjectNode spec = HarnessCli.newSpec(opts("--limit", "1"), catalog());
        assertEquals("{\"levels\": [\"base\"], \"task_ids\": [\"A-1\"], \"trials\": 1, \"agent\": \"jllm\", "
                + "\"opencode_version\": \"latest/download\", \"provider\": \"p\", \"model\": \"m\", \"base_url\": null, \"thinking\": \"high\", "
                + "\"max_turns\": 150, \"max_output\": 32768, \"context\": 200000, \"temperature\": 1.0, \"max_model_len\": 200000, "
                + "\"model_version\": \"unknown\", \"reasoning_parser\": \"unknown\", \"server_thinking\": \"unknown\", \"timeout\": null, \"memory\": \"4g\", \"cpus\": 2.0, \"xmx\": \"1g\", \"max_task_cost\": null, "
                + "\"max_run_cost\": null, \"fake\": false, \"reference\": false}", PyJson.dumps(spec));
    }

    @Test
    void newSpecNeedsExactlyOneSelection() {
        HarnessCli.Exit none = assertThrows(HarnessCli.Exit.class, () -> HarnessCli.newSpec(opts(), catalog()));
        assertTrue(none.getMessage().contains("--id or --limit"));
        assertEquals(2, none.code);
        assertThrows(HarnessCli.Exit.class, () -> HarnessCli.newSpec(opts("--id", "A-1", "--limit", "2"), catalog()));
    }

    @Test
    void fakeRunsHaveOneTrial() throws IOException {
        assertEquals(1, HarnessCli.newSpec(opts("--limit", "1", "--fake"), catalog()).get("trials").asInt());
        HarnessCli.Exit e = assertThrows(HarnessCli.Exit.class, () -> HarnessCli.newSpec(opts("--limit", "1", "--fake", "--trials", "2"), catalog()));
        assertTrue(e.getMessage().contains("one trial"));
        assertEquals(3, HarnessCli.newSpec(opts("--limit", "1", "--trials", "3"), catalog()).get("trials").asInt());
        assertTrue(HarnessCli.newSpec(opts("--limit", "1", "--fake"), catalog()).get("provider").isNull());
    }

    @Test
    void badOptionsExitWith2() {
        assertEquals(2, assertThrows(HarnessCli.Exit.class, () -> HarnessCli.parse(List.of("--agent", "x"))).code);
        assertEquals(2, assertThrows(HarnessCli.Exit.class, () -> HarnessCli.parse(List.of("--workers", "two"))).code);
        assertEquals(2, assertThrows(HarnessCli.Exit.class, () -> HarnessCli.parse(List.of("--list"))).code);
    }

    private static ObjectNode spec(List<String> ids, int trials) throws IOException {
        ObjectNode s = HarnessCli.newSpec(HarnessCli.parse(List.of("--provider", "anthropic", "--model", "claude-haiku-5-5", "--limit", "7",
                "--trials", Integer.toString(trials))), catalog());
        s.putArray("task_ids").addAll(ids.stream().map(JsonNodeFactory.instance::textNode).toList());
        return s;
    }

    @Test
    void allUnitsAreTrialMajorOverEveryTask() throws IOException {
        assertEquals(List.of(new HarnessCli.Unit(1, "A-1"), new HarnessCli.Unit(1, "A-2"), new HarnessCli.Unit(2, "A-1"),
                new HarnessCli.Unit(2, "A-2")), HarnessCli.allUnits(spec(List.of("A-1", "A-2"), 2)));
    }

    @Test
    void resumeKeepsTheOriginalParameters() throws IOException {
        ObjectNode s = spec(List.of("A-1", "A-2"), 2);
        assertEquals(List.of("--model"), HarnessCli.resumeConflicts(HarnessCli.parse(List.of("--resume", "r", "--model", "other")), s));
        assertEquals(List.of(), HarnessCli.resumeConflicts(HarnessCli.parse(List.of("--resume", "r", "--provider", "anthropic",
                "--model", "claude-haiku-5-5", "--workers", "4", "--cpus", "2")), s));
        assertEquals(List.of("--id"), HarnessCli.resumeConflicts(HarnessCli.parse(List.of("--resume", "r", "--id", "A-9")), s));
        assertEquals(List.of("--fake"), HarnessCli.resumeConflicts(HarnessCli.parse(List.of("--resume", "r", "--fake")), s));
        // a spec without levels is a run from before them: base
        assertEquals(List.of(), HarnessCli.resumeConflicts(HarnessCli.parse(List.of("--resume", "r", "--level", "base")), s));
        assertEquals(List.of("--level (the run has base)"),
                HarnessCli.resumeConflicts(HarnessCli.parse(List.of("--resume", "r", "--level", "base", "--level", "lev1")), s));
    }

    @Test
    void exitCodePrecedence() {
        List<TaskRow> errors = List.of(TaskRow.of("A-1", null, "setup_failed"));
        assertEquals(75, HarnessCli.exitCode(true, 2, errors));
        assertEquals(3, HarnessCli.exitCode(false, 1, errors));
        assertEquals(1, HarnessCli.exitCode(false, 0, errors));
        assertEquals(0, HarnessCli.exitCode(false, 0, List.of()));
    }

    /** Every row rewrites run.json with its report; a resume runs only the missing units and keeps the start date. */
    @Test
    void runLeafWritesTheReportIntoRunJson() throws Exception {
        List<String> ran = new ArrayList<>();
        Trial.Runner runner = (env, t, out, trial) -> {
            synchronized (ran) {
                ran.add(trial + " " + t.taskId());
            }
            ObjectNode grade = JsonNodeFactory.instance.objectNode();
            grade.put("task_success", t.taskId().equals("A-1"));
            grade.put("outcome_score", t.taskId().equals("A-1") ? 1.0 : 0.0);
            return new Trial.Result(t.taskId(), new JllmResult("completed", null, 2, 0, JllmResult.Usage.NONE, 0.5, List.of(), 0, null),
                    "", grade, null, 0, null);
        };
        HarnessCli cli = new HarnessCli(tmp, tmp.resolve("results"), e -> null, runner);
        ObjectNode s = spec(List.of("A-1", "A-2"), 1);
        ObjectNode params = JsonNodeFactory.instance.objectNode().put("agent", "jllm");
        HarnessCli.Ctx ctx = new HarnessCli.Ctx(s, null, Map.of("A-1", catalog().get(0), "A-2", catalog().get(1)), 1,
                new HarnessCli.Shared(new RunBudget(new Limits(50, 600, null, null))), "anthropic/claude-haiku-5-5", "jllm", params, false);
        List<String> log = new ArrayList<>();
        HarnessCli.Leaf leaf = cli.runLeaf(ctx, "r1", List.of(new HarnessCli.Unit(1, "A-1"), new HarnessCli.Unit(1, "A-2")), "c0ffee", log::add);
        assertEquals(0, leaf.unfinished());
        assertEquals(2, leaf.rows().size());
        Path runJson = tmp.resolve("results/harness-bench/r1/run.json");
        JsonNode d = PyJson.read(runJson);
        JsonNode rep = d.get("report");
        assertEquals("harness-bench", rep.get("benchmark").asText());
        assertEquals("r1", rep.get("run_id").asText());
        assertEquals("c0ffee", rep.get("commit").asText());
        assertEquals("Passed", rep.get("label").asText());
        assertFalse(rep.get("fake").asBoolean());
        assertEquals("{\"agent\": \"jllm\", \"tasks\": 2, \"trials\": 1}", PyJson.dumps(rep.get("params")));
        assertTrue(rep.get("duration_s").isIntegralNumber());
        assertEquals("[[1, \"A-1\"], [1, \"A-2\"]]", PyJson.dumps(d.get("units")));
        assertEquals(s, d.get("spec"));
        assertEquals(2, d.get("rows").size());
        assertEquals("A-1", rep.get("rows").get(0).get("task_id").asText());
        assertTrue(rep.get("rows").get(0).get("passed").asBoolean());
        assertEquals(0.5, rep.get("rows").get(1).get("cost_usd").asDouble());
        assertTrue(Files.readString(runJson).startsWith("{\n \"spec\": {\n  \"levels\": "), "indent=1 as Python wrote it");
        assertTrue(log.contains("r1 A-1#1: PASS score=1.0 outcome=completed"), log.toString());
        assertFalse(Files.exists(tmp.resolve("results/harness-bench/r1/summary.md")));

        String date = rep.get("date").asText();
        ran.clear();
        leaf = cli.runLeaf(ctx, "r1", List.of(new HarnessCli.Unit(1, "A-1"), new HarnessCli.Unit(1, "A-2"),
                new HarnessCli.Unit(2, "A-1")), "c0ffee", log::add);
        rep = PyJson.read(runJson).get("report");
        assertEquals(List.of("2 A-1"), ran);
        assertEquals(0, leaf.unfinished());
        assertEquals(3, rep.get("rows").size());
        assertEquals(date, rep.get("date").asText());
    }

    @Test
    void usageLimitStopsAndLeavesTheTrialUnrecorded() throws Exception {
        Trial.Runner runner = (env, t, out, trial) -> new Trial.Result(t.taskId(), JllmResult.of("error", "429 insufficient_quota"), "",
                null, null, 0, null);
        HarnessCli cli = new HarnessCli(tmp, tmp.resolve("results"), e -> null, runner);
        HarnessCli.Ctx ctx = new HarnessCli.Ctx(spec(List.of("A-1", "A-2"), 1), null, Map.of("A-1", catalog().get(0), "A-2",
                catalog().get(1)), 1, new HarnessCli.Shared(new RunBudget(new Limits(50, 600, null, null))), "m", "jllm", JsonNodeFactory.instance.objectNode(),
                false);
        HarnessCli.Leaf leaf = cli.runLeaf(ctx, "r2", List.of(new HarnessCli.Unit(1, "A-1"), new HarnessCli.Unit(1, "A-2")), "c", s -> { });
        assertEquals(2, leaf.unfinished());
        assertEquals(List.of("A-1#1"), ctx.shared().usage);
        assertEquals(75, HarnessCli.exitCode(true, leaf.unfinished(), leaf.rows()));
    }

    @Test
    void harnessThinkingIsKeptApartFromItsOtherFigures() {
        ObjectNode mini = Agents.parseTraj("""
                {"messages": [{"role": "assistant", "usage": {"prompt_tokens": 100, "completion_tokens": 40,
                  "completion_tokens_details": {"reasoning_tokens": 25}}}]}""");
        assertEquals(25, mini.get("reasoning").asLong());
        JllmResult r = Trial.tokensResult(new Exec(0, "", ""), mini);
        assertEquals(new JllmResult.Usage(100, 40, 0, 0, 25), r.usage());
        assertEquals(new JllmResult.Usage(1, 2, 3, 4, 5), JllmResult.fromJson(PyJson.MAPPER.createObjectNode().put("outcome", "completed")
                .set("usage", PyJson.MAPPER.createObjectNode().put("input", 1).put("output", 2).put("cacheRead", 3)
                        .put("cacheCreation", 4).put("thinking", 5))).usage());
    }
}
