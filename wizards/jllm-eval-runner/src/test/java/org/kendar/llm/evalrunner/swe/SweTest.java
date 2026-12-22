package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.docker.Processes;
import org.kendar.llm.evalrunner.report.PyJson;
import org.kendar.llm.evalrunner.report.RunReport;
import org.kendar.llm.evalrunner.run.JllmParams;
import org.kendar.llm.evalrunner.run.JllmResult;
import org.kendar.llm.evalrunner.run.Limits;
import org.kendar.llm.evalrunner.run.RunBudget;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The jllm SWE-bench runner without Docker: files, history on a host checkout, prompts, caps, run.json, scoring merge. */
class SweTest {

    @TempDir
    Path tmp;

    private static Instance inst(String id, String patch) {
        ObjectNode raw = JsonNodeFactory.instance.objectNode();
        raw.put("repo", "o/r").put("instance_id", id).put("base_commit", "abc").put("problem_statement", "Fix the bug \"x\"\n");
        if (patch != null) {
            raw.put("patch", patch);
        }
        return Instance.of(raw);
    }

    private Path fixture(String resource, String runId) throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("swe").resolve(runId));
        try (InputStream in = getClass().getResourceAsStream("/swe/" + resource)) {
            Files.write(dir.resolve("run.json"), in.readAllBytes());
        }
        return dir;
    }

    // ---- run.json

    @Test
    void runJsonOfPythonRunsRoundTripsByteForByte() throws IOException {
        // written by the Python runner (fake gold, scored)
        // its spec is completed with the settings it lacks (their defaults), the rest kept as written
        Path dir = fixture("run.json", "pybase");
        JsonNode written = PyJson.read(dir.resolve("run.json"));
        RunState.load(dir).save();
        JsonNode completed = PyJson.read(dir.resolve("run.json"));
        assertEquals("high", completed.get("spec").get("thinking").asText());
        assertEquals("jllm", completed.get("spec").get("agent").asText());
        ((ObjectNode) written.get("spec")).setAll((ObjectNode) completed.get("spec").deepCopy());
        assertEquals(written, completed);
        // from then on it round-trips byte for byte
        String before = Files.readString(dir.resolve("run.json"));
        RunState.load(dir).save();
        assertEquals(before, Files.readString(dir.resolve("run.json")));
        assertTrue(RunReport.read(dir).isPresent());

        // an older run of eval/results/swe without the report object: kept as it is, the report added
        Path old = fixture("run-scored.json", "20261214-203617-b01");
        JsonNode original = PyJson.read(old.resolve("run.json"));
        RunState.load(old).save();
        ObjectNode saved = (ObjectNode) PyJson.read(old.resolve("run.json"));
        assertEquals("Resolved", saved.remove("report").get("label").asText());
        ((ObjectNode) original.get("spec")).setAll((ObjectNode) saved.get("spec").deepCopy()); // completed, as above
        assertEquals(original, saved);
        assertEquals(3, RunReport.read(old).orElseThrow().rows().size());
        RunState state = RunState.load(tmp.resolve("swe/pybase"));
        assertEquals("fake/gold", SweRunner.modelName(state.spec()));
        assertEquals(0, state.unfinished());
        assertTrue(state.finished().contains(new RunState.Key(1, "sphinx-doc__sphinx-8721")));
    }

    @Test
    void specRulesAndMismatches() {
        assertThrows(IllegalArgumentException.class, () -> new RunSpec(List.of("a"), "d", "s", 2, null, null, null, "high", 50, 1800,
                null, null, "gold", "container", RunSpec.DEFAULT_SOURCE, null, "closed", "4g", 2.0, "1g", null, null, List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown"));
        IllegalArgumentException closed = assertThrows(IllegalArgumentException.class, () -> new RunSpec(List.of("a"), "d", "s", 1,
                "anthropic", "m", null, "high", 50, 1800, null, null, null, "container", RunSpec.DEFAULT_SOURCE, null, "closed", "4g",
                2.0, "1g", null, null, List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown"));
        assertTrue(closed.getMessage().contains("--network"));
        assertThrows(IllegalArgumentException.class, () -> new RunSpec(List.of("a"), "d", "s", 1, "anthropic", "m", null, "high", 50,
                1800, null, null, null, "host", RunSpec.DEFAULT_SOURCE, null, "open", "4g", 2.0, "1g", null, null, List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown"));
        RunSpec open = new RunSpec(List.of("a"), "d", "s", 1, "anthropic", "m", null, "high", 50, 1800, null, null, null, "container",
                RunSpec.DEFAULT_SOURCE, null, "open", "4g", 2.0, "1g", null, null, List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown");
        assertEquals("bridge", open.containerNetwork());
        assertEquals("open (internet reachable, not isolated)", open.networkMode());
        assertNull(RunSpec.of(List.of("a"), "gold").containerNetwork());
        assertEquals(open, RunSpec.fromJson(open.toJson()));
        assertEquals(List.of("fake", "net"), RunSpec.of(List.of("a"), "gold").mismatches(
                new RunSpec(List.of("a"), RunSpec.DEFAULT_DATASET, "test", 1, null, null, null, "high", RunSpec.DEFAULT_MAX_TURNS, 1800, null, null, "noop",
                        "container", RunSpec.DEFAULT_SOURCE, null, "open", "4g", 2.0, "1g", null, null, List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown")));
    }

    // ---- prompts, results, caps

    @Test
    void promptsAreTheIssueOrACannedScript() {
        Instance i = inst("a__b-1", "diff --git a/x b/x\n");
        assertEquals("Fix the bug \"x\"\n", Prompts.issue(i));
        ArrayNode gold = Prompts.fakeScript(i, "gold");
        assertEquals(3, gold.size());
        assertEquals("/tmp/gold.patch", gold.get(0).get("toolUses").get(0).get("input").get("path").asText());
        assertEquals("cd /testbed && git apply /tmp/gold.patch", gold.get(1).get("toolUses").get(0).get("input").get("command").asText());
        assertEquals("!cannedlist [{\"text\": \"done\", \"stopReason\": \"end_turn\"}]", Prompts.fake(i, "noop"));
        assertThrows(IllegalArgumentException.class, () -> Prompts.fake(inst("a__b-2", null), "gold"));
        assertThrows(IllegalArgumentException.class, () -> Prompts.fake(inst("a__b-3", "x".repeat(200_000)), "gold"));
        ObjectNode raw = inst("a__b-4", null).raw();
        raw.putArray("fake_edits").addObject().put("path", "/testbed/f.py").put("content", "x = 1\n");
        assertEquals("write_file", Prompts.fakeScript(Instance.of(raw), "edits").get(0).get("toolUses").get(0).get("name").asText());
    }

    @Test
    void resultParsingFinishAndUsageLimits() throws IOException {
        Path f = tmp.resolve("r.json");
        assertEquals("missing", JllmResult.read(f).outcome());
        Files.writeString(f, "{\"outcome\":\"failed\",\"turns\":4,\"usage\":{\"input\":1000000,\"output\":10},\"costUsd\":0,"
                + "\"denied\":[{\"tool\":\"web_fetch\"},{\"tool\":\"bash\"}]}");
        JllmResult r = JllmResult.read(f);
        assertEquals(2, r.deniedCount());
        JllmResult done = SweRunner.finish(r, 1, Map.of("input", 2.0));
        assertEquals("failed", done.outcome());
        assertEquals("failed/refused", done.error());
        assertEquals(2, done.deniedCount());
        assertEquals(2.0, done.costUsd(), 1e-9);
        assertEquals("timeout", SweRunner.finish(JllmResult.missing("x"), null, Map.of()).outcome());
        assertEquals("stuck", SweRunner.finish(JllmResult.of("stuck", null), 2, Map.of()).error());
        assertEquals("unexpected exit code 9", JllmResult.exitCodeMeaning(9));

        assertTrue(SweRunner.isUsageLimit(JllmResult.of("failed", "You have reached your usage limit"), ""));
        assertTrue(SweRunner.isUsageLimit(JllmResult.of("failed", null), "HTTP 429 insufficient quota"));
        assertFalse(SweRunner.isUsageLimit(JllmResult.of("failed", "HTTP 429 rate limited, retry"), ""));
        assertFalse(SweRunner.isUsageLimit(JllmResult.of("completed", "usage limit"), ""));

        Limits limits = new Limits(10, 60, 0.5, 1.0);
        RunBudget budget = new RunBudget(limits);
        JllmResult costly = new JllmResult("completed", null, 12, 0, JllmResult.Usage.NONE, 0.75, List.of(), 0, null);
        assertEquals(List.of("cost 0.7500 USD > cap 0.5000 USD", "turns 12 > cap 10"), budget.record("t", costly));
        assertFalse(budget.exhausted());
        budget.record("u", costly);
        assertTrue(budget.exhausted());
        assertThrows(IllegalArgumentException.class, () -> new Limits(0, 60, null, null));
    }

    @Test
    void cliArgumentsAndTheContainerScript() {
        JllmParams p = SweRunner.params(RunSpec.of(List.of("a"), "gold"), "/jllm/settings.json", Map.of("input", 0.1), null);
        assertEquals(List.of("--mode", "auto", "--sandbox", "none", "--workdir", "/testbed", "--provider", "fake", "--thinking", "high", "--settings",
                "/jllm/settings.json", "--pricing.input-per-million", "0.1", "--max-turns", "150", "--timeout", "1800", "--json-result",
                "/jllm/out/result.json"), p.cliArgs("/testbed", "/jllm/out/result.json"));
        Map<String, String> env = SweCli.checkKeys(new RunSpec(List.of("a"), "d", "s", 1, "anthropic", "m", null, "high", 50, 1800,
                null, null, null, "container", RunSpec.DEFAULT_SOURCE, "n", "closed", "4g", 2.0, "1g", null, null, List.of("PROXY_KEY"),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown"),
                Map.of("ANTHROPIC_API_KEY", "k", "PROXY_KEY", "p", "OTHER", "o"));
        assertEquals("k", env.get("ANTHROPIC_API_KEY"));
        assertEquals("p", env.get("PROXY_KEY"));
        assertFalse(env.containsKey("OTHER"));
        assertEquals("swebench/sweb.eval.x86_64.django_1776_django-11099:latest", SweRunner.imageKey("django__django-11099"));
        assertEquals(List.of("OPENAI_API_KEY", "X"), SweRunner.keyEnvNames("openaiGpt62", List.of("X", "OPENAI_API_KEY")));
    }

    // ---- history on a host checkout

    private static String git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "core.autocrlf=false"));
        cmd.addAll(List.of(args));
        Processes.Result r = Processes.run(cmd, System.getenv(), dir, null, Duration.ofMinutes(1));
        assertEquals(0, r.exit(), r.errText());
        return r.outText().strip();
    }

    /** A fixture repository: base commit, then a later commit (the future the agent must not see). */
    private Path fixtureRepo() throws Exception {
        Path src = Files.createDirectories(tmp.resolve("src"));
        git(src, "init", "-q");
        Files.writeString(src.resolve("a.py"), "x = 1\n");
        git(src, "add", "-A");
        git(src, "commit", "-q", "-m", "base");
        Files.writeString(src.resolve("a.py"), "x = 2\n");
        git(src, "commit", "-q", "-am", "future");
        return src;
    }

    @Test
    void prepareStripsHistoryAndDiffExcludesNoise() throws Exception {
        Path src = fixtureRepo();
        String base = git(src, "rev-parse", "HEAD~1");
        Path work = tmp.resolve("work");
        History.Git g = History.hostGit(work, System.getenv());
        String anchor = History.prepare(g, src.toString(), base, work);
        assertEquals(base, anchor);
        assertEquals(base, git(work, "rev-list", "--all"));
        assertEquals("refs/heads/jllm-base", git(work, "for-each-ref", "--format=%(refname)"));
        assertEquals("", git(work, "remote"));
        assertThrows(IOException.class, () -> History.prepare(g, src.toString(), base, work));

        Files.writeString(work.resolve("a.py"), "x = 3\n");
        Files.writeString(work.resolve("new.py"), "y = 1\n");
        Files.createDirectories(work.resolve("__pycache__"));
        Files.writeString(work.resolve("__pycache__/a.pyc"), "bin");
        Files.createDirectories(work.resolve("build"));
        Files.writeString(work.resolve("build/out.txt"), "o");
        Files.writeString(work.resolve(".gitignore"), "build/\n");
        String patch = History.diff(g, anchor);
        assertTrue(patch.contains("diff --git a/a.py b/a.py") && patch.contains("diff --git a/new.py b/new.py"), patch);
        assertFalse(patch.contains("pycache") || patch.contains("build/out.txt"), patch);
        assertEquals(3, History.patchStats(patch)[1]); // a.py, new.py, .gitignore
    }

    @Test
    void historyCheckRefusesAReachableFuture() throws Exception {
        Path src = fixtureRepo();
        String base = git(src, "rev-parse", "HEAD~1");
        History.Git g = History.hostGit(src, System.getenv());
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> History.check(g, base));
        assertTrue(e.getMessage().startsWith("history not clean: HEAD is not base_commit nor its setup commit: future"), e.getMessage());
        assertEquals(List.of(), History.problems("a b", "b a", List.of("SWE-bench")));
        assertEquals(List.of("1 commit(s) reachable that HEAD does not contain"), History.problems("a b c", "a b", List.of()));
        History.strip(g);
        History.check(History.hostGit(src, System.getenv()), git(src, "rev-parse", "HEAD"));
    }

    // ---- execute and scoring

    private SweRunner.Env env() {
        return new SweRunner.Env(tmp.resolve("jar"), tmp.resolve("settings.json"), null, null, Map.of(), System.getenv(), false, null,
                null);
    }

    private RunState state(RunSpec spec) throws IOException {
        ObjectNode info = JsonNodeFactory.instance.objectNode().put("date", "2026-12-17T10:00:00").put("commit", "c");
        info.putObject("params");
        Path run = Files.createDirectories(tmp.resolve("swe").resolve("r1"));
        return new RunState(run.resolve("run.json"), spec, info, List.of(), false);
    }

    private static SweRunner.Attempt attempt(Instance i, String outcome, String error, String patch, String stderr) {
        JllmResult r = new JllmResult(outcome, null, 2, 10, JllmResult.Usage.NONE, 0.0, List.of(), 0, error);
        return new SweRunner.Attempt(new SweRunner.Prediction(i.instanceId(), "fake/gold", patch), r, r, null, stderr, patch.length(),
                patch.isEmpty() ? 0 : 1);
    }

    @Test
    void executeRunsEveryInstanceWritesRowsAndPredictions() throws Exception {
        List<Instance> insts = List.of(inst("a__a-1", "p"), inst("b__b-2", "p"), inst("c__c-3", "p"));
        RunSpec spec = RunSpec.of(insts.stream().map(Instance::instanceId).toList(), "gold");
        RunState state = state(spec);
        Path run = state.path().getParent();
        List<String> log = Collections.synchronizedList(new ArrayList<>());
        int code = SweRunner.execute(state, insts, run, env(), 3, Map.of(),
                (i, t, s, e, d, p) -> attempt(i, "completed", null, i.instanceId().startsWith("b") ? "" : "diff --git a/x b/x\n", ""),
                log::add);
        assertEquals(SweRunner.EXIT_OK, code);
        List<String> lines = Files.readAllLines(run.resolve("trial-1/predictions.jsonl"));
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).startsWith("{\"instance_id\": \"a__a-1\", \"model_name_or_path\": \"fake/gold\""), lines.get(0));
        JsonNode saved = PyJson.read(run.resolve("run.json"));
        assertEquals(3, saved.get("rows").size());
        assertEquals("Patch", saved.get("report").get("label").asText());
        assertEquals(List.of(true, false, true), List.of(saved.get("report").get("rows").get(0).get("passed").asBoolean(),
                saved.get("report").get("rows").get(1).get("passed").asBoolean(), saved.get("report").get("rows").get(2).get("passed").asBoolean()));
        assertEquals(3, log.size());

        // scoring: the harness reports a and leaves c out (error); b's empty patch is unresolved
        AtomicInteger harnessRuns = new AtomicInteger();
        boolean scored = SweScorer.score(state, run, 1, (pred, runId, cwd, ds, sp, w, ids) -> {
            harnessRuns.incrementAndGet();
            assertEquals("r1-t1", runId);
            assertEquals(List.of("a__a-1", "b__b-2", "c__c-3"), ids);
            Files.writeString(cwd.resolve("fake__gold.r1-t1.json"), "{\"resolved_ids\":[\"a__a-1\"],\"empty_patch_ids\":[\"b__b-2\"]}");
            return 0;
        }, log::add);
        assertTrue(scored);
        JsonNode after = PyJson.read(run.resolve("run.json"));
        assertEquals("Resolved", after.get("report").get("label").asText());
        List<String> res = new ArrayList<>();
        after.get("rows").forEach(r -> res.add(r.get("task_id").asText() + "=" + r.get("resolution").asText()));
        assertEquals(List.of("a__a-1=resolved", "b__b-2=unresolved", "c__c-3=error"), res.stream().sorted().toList());
        assertEquals(1, harnessRuns.get());
    }

    @Test
    void scoringWithoutReportExplainsTheCauseAndAllEmptySkipsTheHarness() throws Exception {
        Instance a = inst("a__a-1", "p");
        RunState state = state(RunSpec.of(List.of(a.instanceId()), "noop"));
        Path run = state.path().getParent();
        SweRunner.execute(state, List.of(a), run, env(), 1, Map.of(), (i, t, s, e, d, p) -> attempt(i, "completed", null, "", ""), x -> { });
        assertTrue(SweScorer.score(state, run, 1, (pred, runId, cwd, ds, sp, w, ids) -> {
            throw new AssertionError("no harness for empty patches");
        }, x -> { }));
        assertEquals("unresolved", state.rows().get(0).get("resolution").asText());

        Instance b = inst("b__b-1", "p");
        Files.walk(tmp.resolve("swe")).sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        RunState other = state(RunSpec.of(List.of(b.instanceId()), "gold"));
        SweRunner.execute(other, List.of(b), other.path().getParent(), env(), 1, Map.of(),
                (i, t, s, e, d, p) -> attempt(i, "completed", null, "diff", ""), x -> { });
        List<String> log = new ArrayList<>();
        assertFalse(SweScorer.score(other, other.path().getParent(), 1, (pred, runId, cwd, ds, sp, w, ids) -> {
            Files.writeString(cwd.resolve(SweScorer.ERROR_LOG), "Traceback (most recent call last):\n  x\nReadTimeout: Read timed out.\n");
            return 1;
        }, log::add));
        assertTrue(String.join("\n", log).contains("cause: ReadTimeout: Read timed out."), log.toString());
        assertTrue(String.join("\n", log).contains("docker ps -a"), log.toString());
        assertFalse(other.scored());
    }

    @Test
    void usageLimitStopsAndSetupFailuresStayUnfinished() throws Exception {
        List<Instance> insts = List.of(inst("a__a-1", "p"), inst("b__b-2", "p"), inst("c__c-3", "p"));
        RunState state = state(RunSpec.of(insts.stream().map(Instance::instanceId).toList(), "gold"));
        Path run = state.path().getParent();
        List<String> log = new ArrayList<>();
        int code = SweRunner.execute(state, insts, run, env(), 1, Map.of(), (i, t, s, e, d, p) -> switch (i.instanceId()) {
            case "a__a-1" -> attempt(i, "setup_failed", "docker gone", "", "");
            case "b__b-2" -> attempt(i, "failed", "credit balance is too low", "", "");
            default -> throw new AssertionError("started after the stop");
        }, log::add);
        assertEquals(SweRunner.EXIT_USAGE_LIMIT, code);
        assertEquals(3, state.unfinished());
        assertTrue(log.get(log.size() - 1).startsWith("usage limit or quota reached; run stopped: b__b-2: credit balance"), log.toString());

        // a resume runs what has no final row: the setup failure again, the others for the first time
        List<String> ran = Collections.synchronizedList(new ArrayList<>());
        code = SweRunner.execute(RunState.load(run), insts, run, env(), 2, Map.of(), (i, t, s, e, d, p) -> {
            ran.add(i.instanceId());
            return attempt(i, "completed", null, "diff", "");
        }, x -> { });
        assertEquals(SweRunner.EXIT_OK, code);
        assertEquals(List.of("a__a-1", "b__b-2", "c__c-3"), ran.stream().sorted().toList());
        List<String> predicted = new ArrayList<>();
        for (String line : Files.readAllLines(run.resolve("trial-1/predictions.jsonl"))) {
            predicted.add(PyJson.MAPPER.readTree(line).get("instance_id").asText());
        }
        assertEquals(List.of("a__a-1", "b__b-2", "c__c-3"), predicted); // deduplicated, in instance order
    }

    @Test
    void anUnansweredModelApiStopsTheRunAfterAStreak() throws Exception {
        List<Instance> insts = new ArrayList<>();
        for (int n = 1; n <= 5; n++) {
            insts.add(inst("a__a-" + n, "p"));
        }
        RunState state = state(RunSpec.of(insts.stream().map(Instance::instanceId).toList(), "gold"));
        List<String> log = new ArrayList<>();
        AtomicInteger started = new AtomicInteger();
        int code = SweRunner.execute(state, insts, state.path().getParent(), env(), 1, Map.of(), (i, t, s, e, d, p) -> {
            started.incrementAndGet();
            return attempt(i, "failed", "API call failed after 5 retries", "", "");
        }, log::add);
        assertEquals(SweRunner.EXIT_INCOMPLETE, code);
        assertEquals(3, started.get());
        assertTrue(log.stream().anyMatch(l -> l.startsWith("model API unreachable for 3 instances in a row")), log.toString());
    }

    @Test
    void costCapLeavesInstancesUnfinished() throws Exception {
        List<Instance> insts = List.of(inst("a__a-1", "p"), inst("b__b-2", "p"));
        RunSpec spec = new RunSpec(insts.stream().map(Instance::instanceId).toList(), "d", "test", 1, null, null, null, "high", 50, 1800,
                null, 0.5, "gold", "container", RunSpec.DEFAULT_SOURCE, null, "closed", "4g", 2.0, "1g", null, null, List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown");
        RunState state = state(spec);
        int code = SweRunner.execute(state, insts, state.path().getParent(), env(), 1, Map.of(), (i, t, s, e, d, p) ->
                new SweRunner.Attempt(new SweRunner.Prediction(i.instanceId(), "m", "x"),
                        new JllmResult("completed", null, 1, 1, JllmResult.Usage.NONE, 1.0, List.of(), 0, null),
                        new JllmResult("completed", null, 1, 1, JllmResult.Usage.NONE, 1.0, List.of(), 0, null), null, "", 1, 1), x -> { });
        assertEquals(SweRunner.EXIT_INCOMPLETE, code);
        assertEquals(1, state.unfinished());
        assertTrue(PyJson.read(state.path()).get("report").get("capped").asBoolean());
    }

    // ---- the command line

    @Test
    void optionsSizesKeysAndResume() throws IOException {
        SweCli.Options a = SweCli.parse(List.of("--fake", "--limit", "3"));
        assertEquals("gold", a.fake);
        assertEquals(3, a.limit);
        assertEquals("noop", SweCli.parse(List.of("--fake", "noop")).fake);
        assertTrue(SweCli.parse(List.of("--provider", "p")).pruneImages);
        assertFalse(SweCli.parse(List.of("--no-prune-images")).pruneImages);
        assertEquals(2, assertThrows(SweCli.Exit.class, () -> SweCli.parse(List.of("--bogus", "x"))).code);
        assertEquals(2, assertThrows(SweCli.Exit.class, () -> SweCli.parse(List.of("--fake", "maybe"))).code);
        assertThrows(SweCli.Exit.class, () -> SweCli.sizeOf(SweCli.parse(List.of("--provider", "p")), false));
        assertThrows(SweCli.Exit.class, () -> SweCli.sizeOf(SweCli.parse(List.of("--id", "a", "--limit", "1")), false));
        assertThrows(SweCli.Exit.class, () -> SweCli.sizeOf(SweCli.parse(List.of("--id", "a", "--trials", "2")), true));
        assertEquals(List.of(-1, 3), toList(SweCli.sizeOf(SweCli.parse(List.of("--id", "a", "--trials", "3")), false)));

        RunSpec spec = new RunSpec(List.of("a"), "d", "test", 1, "anthropic", "m", null, "high", 50, 1800, null, null, null,
                "container", RunSpec.DEFAULT_SOURCE, "n", "closed", "4g", 2.0, "1g", null, null, List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown");
        SweCli.Exit noKey = assertThrows(SweCli.Exit.class, () -> SweCli.checkKeys(spec, Map.of()));
        assertTrue(noKey.getMessage().contains("ANTHROPIC_API_KEY"));
        assertEquals(Map.of("ANTHROPIC_API_KEY", "k"), SweCli.checkKeys(spec, Map.of("ANTHROPIC_API_KEY", "k", "X", "y")));

        SweCli.checkResume(SweCli.parse(List.of("--resume", "r", "--model", "m", "--cpus", "2")), spec);
        SweCli.Exit changed = assertThrows(SweCli.Exit.class, () -> SweCli.checkResume(SweCli.parse(List.of("--resume", "r",
                "--model", "other", "--max-turns", "9", "--id", "b")), spec));
        assertEquals("ERROR: a resume keeps the original parameters; differing: --model; --max-turns; --id", changed.getMessage());

        Path prompt = Files.writeString(tmp.resolve("p.md"), "be brief");
        RunSpec withPrompt = new RunSpec(List.of("a"), "d", "test", 1, null, null, null, "high", 50, 1800, null, null, "gold",
                "container", RunSpec.DEFAULT_SOURCE, null, "closed", "4g", 2.0, "1g", prompt.toString(), Profile.sha256(prompt), List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown");
        SweCli.checkResume(SweCli.parse(List.of()), withPrompt);
        Files.writeString(prompt, "be verbose");
        assertTrue(assertThrows(SweCli.Exit.class, () -> SweCli.checkResume(SweCli.parse(List.of()), withPrompt)).getMessage()
                .contains("changed or is missing"));
    }

    private static List<Integer> toList(int[] v) {
        return List.of(v[0], v[1]);
    }

    @Test
    void modelServerIsAwaitedThenRefused() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        SweCli cli = new SweCli(tmp, tmp, e -> null, (d, s, ids, l) -> List.of(), url -> {
            asked.incrementAndGet();
            assertEquals("http://h:8080/v1/models", url);
            throw new IOException("refused");
        }, (i, t, s, e, d, p) -> null, (e, l) -> null, 300, 50);
        RunSpec spec = new RunSpec(List.of("a"), "d", "test", 1, "llamacpp", "m", "http://h:8080/v1/", "high", 50, 1800, null, null,
                null, "container", RunSpec.DEFAULT_SOURCE, null, "open", "4g", 2.0, "1g", null, null, List.of(),
                "jllm", null, 32768, 200000, 1.0, 200000, "unknown", "unknown", "unknown");
        List<String> log = new ArrayList<>();
        SweCli.Exit e = assertThrows(SweCli.Exit.class, () -> cli.checkModelServer(spec, log::add));
        assertTrue(e.getMessage().startsWith("ERROR: the model server does not answer at http://h:8080/v1/models"));
        assertTrue(asked.get() >= 2 && log.get(0).startsWith("waiting for the model server"));
    }

    @Test
    void anyAnswerBelow500MeansTheServerIsUp() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            int code = Integer.parseInt(x.getRequestURI().getPath().substring(1).split("/")[0]);
            x.sendResponseHeaders(code, -1);
            x.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            SweCli.ask(base + "200/models");
            SweCli.ask(base + "401/models");
            SweCli.ask(base + "404/models");
            IOException loading = assertThrows(IOException.class, () -> SweCli.ask(base + "503/models"));
            assertEquals("HTTP Error 503", loading.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void settingsProfileIsValidAndDeniesTheOutside() throws IOException {
        Path repo = Path.of("").toAbsolutePath().getParent().getParent();
        JsonNode settings = PyJson.read(Profile.settingsFile(repo));
        assertEquals(List.of(), Profile.settingsProblems(settings));
        ObjectNode bad = (ObjectNode) settings.deepCopy();
        bad.putArray("providers").addObject().put("fast", true);
        ((ArrayNode) bad.get("permissions").get("deny")).removeAll().add("task");
        List<String> problems = Profile.settingsProblems(bad);
        assertTrue(problems.contains("permissions.deny lacks 'web_fetch'"));
        assertTrue(problems.contains("a fast provider is set (auto mode would run the classifier)"));
    }

    @Test
    void instancesFromJsonl() throws IOException {
        Path f = tmp.resolve("i.jsonl");
        Files.writeString(f, PyJson.dumps(inst("a__a-1", null).raw()) + "\n\n" + PyJson.dumps(inst("b__b-2", null).raw()) + "\n");
        assertEquals(2, Instance.load(f, null, null).size());
        assertEquals("b__b-2", Instance.load(f, List.of("b__b-2"), null).get(0).instanceId());
        assertEquals(1, Instance.load(f, null, 1).size());
        Files.writeString(f, "{\"instance_id\":\"x\"}\n");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Instance.load(f, null, null));
        assertTrue(e.getMessage().contains(":1: bad instance"), e.getMessage());
    }

    @Test
    void pythonJsonFormat() {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("a", 0.0).put("b", 1e-5).put("c", "é\u007f\"").putNull("d").putArray("e");
        o.putObject("f").put("g", 1);
        assertEquals("{\"a\": 0.0, \"b\": 1e-05, \"c\": \"\\u00e9\\u007f\\\"\", \"d\": null, \"e\": [], \"f\": {\"g\": 1}}", PyJson.dumps(o));
        assertEquals("{\n \"a\": 0.0,\n \"b\": 1e-05,\n \"c\": \"\\u00e9\\u007f\\\"\",\n \"d\": null,\n \"e\": [],\n \"f\": {\n  \"g\": 1\n }\n}",
                PyJson.dumps(o, 1));
    }
}
