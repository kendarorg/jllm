package org.kendar.llm.evalrunner.driver;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.DockerHost;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.Workspace;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.BenchCatalog;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.job.JobManager;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The drivers' steps, run against a recording job context: no process is started. */
class DriversTest {

    @TempDir
    Path root;

    private Workspace workspace;
    private BenchCatalog catalog;
    private Map<String, String> env;
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-17T10:00:00Z"), ZoneId.of("UTC"));

    /** Records the commands; exit codes and outputs come from the test. */
    static final class Recorder implements JobManager.JobContext {
        final List<String> commands = new ArrayList<>();
        final List<Map<String, String>> envs = new ArrayList<>();
        final List<String> log = new ArrayList<>();
        Function<String, Integer> exits = c -> 0;
        Function<String, String> outputs = c -> "";
        private final Map<String, String> env;

        Recorder(Map<String, String> env) {
            this.env = env;
        }

        private String record(List<String> command, Map<String, String> extraEnv) {
            List<String> shown = new ArrayList<>(command);
            shown.set(0, Path.of(shown.get(0)).getFileName().toString().replaceFirst("\\.(exe|cmd)$", ""));
            String line = String.join(" ", shown);
            commands.add(line);
            envs.add(extraEnv);
            return line;
        }

        @Override
        public String jobId() {
            return "20261217-100000-test";
        }

        @Override
        public Map<String, String> env() {
            return env;
        }

        @Override
        public void log(String line) {
            log.add(line);
        }

        @Override
        public int exec(List<String> command, Path dir, Map<String, String> extraEnv) {
            return exits.apply(record(command, extraEnv));
        }

        @Override
        public JobManager.Captured capture(List<String> command, Path dir, Map<String, String> extraEnv) {
            String line = record(command, extraEnv);
            return new JobManager.Captured(exits.apply(line), outputs.apply(line));
        }

        @Override
        public void sleep(long millis) {
        }

        @Override
        public int call(JobManager.Step step, List<String> args, Map<String, String> extraEnv) {
            List<String> command = new ArrayList<>(List.of(step.name()));
            command.addAll(args);
            return exits.apply(record(command, extraEnv));
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        Path bin = Files.createDirectories(root.resolve("bin"));
        for (String tool : List.of("uv", "mvn", "docker")) {
            for (String name : List.of(tool, tool + ".exe", tool + ".cmd")) {
                Path file = Files.writeString(bin.resolve(name), "");
                file.toFile().setExecutable(true);
            }
        }
        Files.createDirectories(root.resolve("eval/jllm-swe"));
        Files.createDirectories(root.resolve("eval/presets"));
        Files.createDirectories(root.resolve("eval/jllm-eval/docker"));
        Files.writeString(root.resolve("eval/jllm-eval/docker/strong.env"), "LLAMA_IMAGE=img\nLLAMA_PORT=8080\n"
                + "MODELS_DIR=/m\nCACHE_DIR=/m/cache\nMODEL_FILE=q.gguf\nMODEL_ALIAS=q\nCTX_TOKENS=1000\n");
        org.kendar.llm.evalrunner.harness.UpstreamFixture.pin(root);
        Path upstream = root.resolve(".downloaded-libs/harness-bench");
        org.kendar.llm.evalrunner.harness.UpstreamFixture.write(upstream, "Software Engineering", List.of("A-1", "A-2"));
        org.kendar.llm.evalrunner.harness.UpstreamFixture.write(upstream, "D", List.of("D-1", "D-2", "D-3", "D-4", "D-5", "D-6", "D-7"));
        workspace = new Workspace(root);
        catalog = BenchCatalog.load();
        env = new HashMap<>(Map.of("PATH", bin.toString(), "PATHEXT", ".EXE;.CMD"));
    }

    private Driver.Plan plan(String benchId, Map<String, String> values) {
        Bench bench = catalog.get(benchId);
        CommandBuilder.Command command = CommandBuilder.build(bench, values, workspace);
        return Drivers.get(bench.driver()).plan(bench, command, new Driver.Context(workspace, env, clock,
                (d, s, limit) -> limit == null ? datasetIds : datasetIds.subList(0, Math.min(limit, datasetIds.size())),
                e -> new DockerHost.Selection("tcp://d:2375", List.of())));
    }

    private Recorder run(Driver.Plan plan, Function<String, Integer> exits, Function<String, String> outputs) throws Exception {
        Recorder recorder = new Recorder(env);
        recorder.exits = exits;
        recorder.outputs = outputs;
        recorder.log.add("exit " + plan.script().run(recorder));
        return recorder;
    }

    private List<String> datasetIds = List.of();

    private Function<String, String> ids(String... ids) {
        datasetIds = List.of(ids);
        return c -> "";
    }

    private static String stamp() {
        return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(Instant.parse("2026-12-17T10:00:00Z").atZone(ZoneId.systemDefault()));
    }

    @Test
    void sweJllmRunsInBatchesOfTheWorkers() throws Exception {
        Recorder r = run(plan("swe-jllm", Map.of("limit", "3", "workers", "2")), c -> 0, ids("a", "b", "c"));
        String s = stamp();
        assertEquals(List.of(
                "jllm-swe --run-id " + s + "-b01 --id a --id b --provider anthropic --model claude-haiku-5-5 --net closed --workers 2",
                "jllm-swe --run-id " + s + "-b02 --id c --provider anthropic --model claude-haiku-5-5 --net closed --workers 2"),
                r.commands);
        assertEquals("tcp://d:2375", r.envs.get(0).get("DOCKER_HOST"));
        assertTrue(r.log.contains("exit 0"));
        // the total is written by the runner itself; nothing was scored, so nothing is recorded
        assertTrue(Files.isRegularFile(root.resolve("eval/results/swe/" + s + "-total.md")));
        assertTrue(r.log.stream().anyMatch(l -> l.contains("not recorded")), r.log.toString());
    }

    @Test
    void sweJllmResumesAFailedBatchOnceAndStopsOnUsageLimit() throws Exception {
        // the batch started (its results folder exists): only such a batch is resumed
        Files.createDirectories(root.resolve("eval/results/swe/" + stamp() + "-b01"));
        Recorder failed = run(plan("swe-jllm", Map.of("limit", "1")), c -> c.startsWith("jllm-swe") ? 1 : 0, ids("a"));
        assertTrue(failed.commands.contains("jllm-swe --resume " + stamp() + "-b01"));
        assertTrue(failed.log.contains("exit 1"));

        Recorder quota = run(plan("swe-jllm", Map.of("limit", "2", "batchSize", "1")), c -> c.contains("--run-id") ? 75 : 0, ids("a", "b"));
        assertEquals(List.of("jllm-swe --run-id " + stamp() + "-b01 --id a --provider anthropic --model claude-haiku-5-5 --net closed"),
                quota.commands); // the second batch never starts
        assertTrue(quota.log.contains("exit 75"));
    }

    @Test
    void sweJllmSingleRunForFakeIdsResumeAndBatchZero() throws Exception {
        Recorder fake = run(plan("swe-jllm", Map.of("fake", "gold", "limit", "3")), c -> 0, c -> "");
        assertEquals(List.of(
                "jllm-swe --provider anthropic --model claude-haiku-5-5 --fake gold --limit 3 --net closed"), fake.commands);
        Recorder zero = run(plan("swe-jllm", Map.of("all", "true", "batchSize", "0")), c -> 0, ids("a", "b"));
        assertEquals(List.of(
                "jllm-swe --provider anthropic --model claude-haiku-5-5 --net closed --id a --id b"), zero.commands);
    }

    @Test
    void miniNeedsTheKeyWritesItsOverridesAndScoresEachBatch() throws Exception {
        RunnerException missing = assertThrows(RunnerException.class, () -> plan("swe-mini", Map.of("limit", "2")));
        assertTrue(missing.getMessage().contains("ANTHROPIC_API_KEY"));
        env.put("ANTHROPIC_API_KEY", "k");
        Path out = root.resolve("eval/results/mini/" + stamp());
        // the agent writes preds.json, the official harness its report: simulated by the recorder
        Function<String, Integer> fakeTools = c -> {
            try {
                for (String batch : List.of("batch-01", "batch-02")) {
                    Path dir = out.resolve(batch);
                    String id = "batch-01".equals(batch) ? "a" : "b";
                    if (c.contains("mini-extra") && c.endsWith(dir.toString())) {
                        Files.writeString(dir.resolve("preds.json"), "{\"" + id + "\":{\"model_patch\":\"diff\"}}");
                    }
                    if (c.contains("run_evaluation") && c.contains(dir.resolve("predictions.jsonl").toString())) {
                        Files.writeString(dir.resolve("anthropic__claude-haiku-5-5." + stamp() + "-" + batch + ".json"),
                                "batch-01".equals(batch) ? "{\"resolved_ids\":[\"a\"]}" : "{\"resolved_ids\":[]}");
                    }
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return 0;
        };
        Recorder r = run(plan("swe-mini", Map.of("limit", "2", "workers", "1", "maxTurns", "7")), fakeTools, ids("a", "b"));
        assertTrue(Files.readString(out.resolve("overrides.yaml")).contains("step_limit: 7"));
        assertTrue(r.commands.contains("uv tool run --from mini-swe-agent mini-extra swebench --subset "
                + "MariusHobbhahn/swe-bench-verified-mini --split test --filter ^(a)$ -c swebench.yaml -c "
                + out.resolve("overrides.yaml") + " -m anthropic/claude-haiku-5-5 -w 1 -o " + out.resolve("batch-01")));
        assertTrue(r.commands.stream().anyMatch(c -> c.contains("-m swebench.harness.run_evaluation") && c.contains("--instance_ids b")),
                r.commands.toString());
        assertTrue(r.commands.stream().anyMatch(c -> c.startsWith("docker rmi")), r.commands.toString());
        assertTrue(Files.readString(out.resolve("batch-01/summary.md")).contains("Resolved: 1/1"));
        assertTrue(Files.readString(out.resolve("batch-02/summary.md")).contains("Resolved: 0/1"), Files.readString(out.resolve("batch-02/summary.md")));
        assertTrue(Files.readString(out.resolve("total.md")).contains("TOTAL resolved: 1/2"));
        assertEquals("ignore_errors", r.envs.get(r.envs.size() - 1).get("MSWEA_COST_TRACKING"));
    }

    @Test
    void agentBatchesWithASummaryAreSkippedOnResume() throws Exception {
        Path run = Files.createDirectories(root.resolve("eval/results/opencode/20261201-000000/batch-01"));
        Files.writeString(run.resolve("summary.md"), "# done");
        ids("a", "b"); // batch-01 is done, batch-02 runs
        Recorder r = run(plan("swe-opencode", Map.of("resume", "20261201-000000", "model", "m", "baseUrl", "http://h/v1",
                        "workers", "1", "score", "false")), c -> 0,
                c -> "");
        long agentRuns = r.commands.stream().filter(c -> c.contains("opencode-swe")).count();
        assertEquals(1, agentRuns);
        String agent = r.commands.stream().filter(c -> c.contains("opencode-swe")).findFirst().orElseThrow();
        assertTrue(agent.contains("--id b --dataset"), agent);
        assertTrue(agent.contains("--network bridge --context 131072 --max-output 16384 --version latest/download"), agent);
        int at = r.commands.indexOf(agent);
        assertEquals("tcp://d:2375", r.envs.get(at).get("DOCKER_HOST"));
        // the agent left no preds.json in batch-02: no scoring, no pruning, the job fails
        assertTrue(r.log.stream().anyMatch(l -> l.contains("preds.json") && l.contains("missing")), r.log.toString());
        assertFalse(r.commands.stream().anyMatch(c -> c.contains("run_evaluation") || c.startsWith("docker rmi")));
        assertTrue(r.log.contains("exit 1"));
    }

    /** A run.json with a report of {@code model}: one row per cost. */
    static void runJson(Path runDir, String model, long unfinished, boolean capped, boolean fake, double... costs) throws IOException {
        Files.createDirectories(runDir);
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < costs.length; i++) {
            rows.append(i == 0 ? "" : ",").append("{\"task_id\":\"t").append(i).append("\",\"passed\":true,\"outcome\":\"completed\","
                    + "\"turns\":1,\"cost_usd\":").append(costs[i]).append(",\"duration_ms\":1000,\"over_cap\":[],\"error\":null,"
                    + "\"trial\":1,\"denied\":0,\"patch_bytes\":null,\"patch_files\":null,\"tokens_in\":1,\"tokens_out\":1,"
                    + "\"cache_read\":0,\"cache_write\":0}");
        }
        Files.writeString(runDir.resolve("run.json"), "{\"report\":{\"benchmark\":\"" + runDir.getParent().getFileName()
                + "\",\"run_id\":\"" + runDir.getFileName() + "\",\"date\":\"2026-12-17T10:00:00\",\"model\":\"" + model
                + "\",\"commit\":\"c\",\"params\":{},\"label\":\"Passed\",\"unfinished\":" + unfinished + ",\"capped\":" + capped
                + ",\"fake\":" + fake + ",\"duration_s\":5,\"rows\":[" + rows + "]}}");
    }

    @Test
    void harnessBenchFakeRunsAsOneRunOnTheListedTasks() throws Exception {
        Path leaf = root.resolve("eval/results/harness-bench/" + stamp());
        runJson(leaf, "fake", 0, false, true, 0.0);
        Recorder r = run(plan("harness-bench", Map.of("limit", "1", "run", "fake")), c -> 0, c -> "");
        assertEquals(List.of("jllm-harness-bench --run-id " + stamp() + " --id A-1 --provider anthropic --model claude-haiku-5-5 --level base --fake"),
                r.commands);
        assertEquals("tcp://d:2375", r.envs.get(0).get("DOCKER_HOST"));
        assertTrue(Files.readString(leaf.resolve("summary.md")).contains("Passed: 1/1"));
        assertFalse(Files.exists(root.resolve("eval/results.json")), "a fake run is never recorded");
        assertTrue(plan("harness-bench", Map.of("limit", "1", "run", "fake")).display().contains("# estimate: none (fake model)"));
    }

    @Test
    void harnessBenchPlansBatchesWritesThePlanAndTheTotal() throws Exception {
        String s = stamp();
        Path bench = root.resolve("eval/results/harness-bench");
        // jllm-harness-bench writes the run.json of each batch: simulated by the recorder
        Function<String, Integer> leaf = c -> {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("--run-id (\\S+)").matcher(c);
            try {
                if (m.find()) {
                    runJson(bench.resolve(m.group(1)), "anthropic/claude-haiku-5-5", 0, false, false, 0.1);
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return 0;
        };
        Recorder r = run(plan("harness-bench", Map.of("all", "true", "trials", "2", "levels", "lev1")), leaf, c -> "");
        String opts = " --agent jllm --provider anthropic --model claude-haiku-5-5 --trials 2 --level lev1";
        assertEquals(List.of("jllm-harness-bench --run-id " + s + "-b01 --id D-1 --id D-2 --id D-3 --id D-4 --id D-5" + opts,
                "jllm-harness-bench --run-id " + s + "-b02 --id D-6 --id D-7" + opts), r.commands);
        com.fasterxml.jackson.databind.JsonNode plan = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(root.resolve("eval/results/harness-bench/" + s + "/run.json").toFile());
        assertEquals(2, plan.get("batches").size());
        assertEquals(s + "-b02", plan.get("batches").get(1).get("run").asText());
        assertEquals(10, plan.get("batches").get(0).get("units").size());
        assertEquals(4, plan.get("batches").get(1).get("units").size());
        assertEquals("[1,\"D-6\"]", plan.get("batches").get(1).get("units").get(0).toString());
        assertEquals("claude-haiku-5-5", plan.get("spec").get("model").asText());
        assertEquals("[\"lev1\"]", plan.get("spec").get("levels").toString());
        assertTrue(r.log.stream().anyMatch(l -> l.contains("recorded in eval/data")), r.log.toString());
        assertTrue(Files.isRegularFile(root.resolve("eval/data/harness-bench.jsonl")));
        assertTrue(Files.isRegularFile(bench.resolve(s + "-total.md")));
        assertTrue(Files.isRegularFile(bench.resolve(s + "-b02/summary.md")));
        // the reports see the plan: two batches planned
        assertTrue(new org.kendar.llm.evalrunner.report.Reports(root.resolve("eval/results")).findRuns().stream()
                .anyMatch(e -> e.stamp().equals(s) && Integer.valueOf(2).equals(e.planned())));
    }

    @Test
    void harnessBenchResumesAFailedBatchOnceAndStopsOnUsageLimit() throws Exception {
        String s = stamp();
        Recorder failed = run(plan("harness-bench", Map.of("limit", "2", "batchSize", "1")),
                c -> c.contains("--run-id " + s + "-b01") ? 1 : 0, c -> "");
        assertEquals("jllm-harness-bench --resume " + s + "-b01", failed.commands.get(1));
        assertTrue(failed.commands.get(2).contains("--run-id " + s + "-b02"), failed.commands.toString());
        assertTrue(failed.log.contains("exit 0"), "the resume succeeded");

        Recorder quota = run(plan("harness-bench", Map.of("limit", "2", "batchSize", "1")),
                c -> c.contains("--run-id") ? 75 : 0, c -> "");
        assertEquals(1, quota.commands.size(), quota.commands.toString());
        assertTrue(quota.log.contains("exit 75"));
    }

    @Test
    void harnessBenchResumeOfAPlanSkipsTheFinishedBatches() throws Exception {
        Path bench = root.resolve("eval/results/harness-bench");
        String s = "20261201-000000";
        Files.createDirectories(bench.resolve(s));
        Files.writeString(bench.resolve(s).resolve("run.json"), "{\"spec\":{\"provider\":\"p\",\"model\":\"m\",\"args\":"
                + "[\"--provider\",\"p\",\"--model\",\"m\"]},\"batches\":[{\"run\":\"" + s + "-b01\",\"units\":[[1,\"A\"]]},"
                + "{\"run\":\"" + s + "-b02\",\"units\":[[1,\"B\"]]},{\"run\":\"" + s + "-b03\",\"units\":[[1,\"C\"],[2,\"C\"]]}]}");
        runJson(bench.resolve(s + "-b01"), "p/m", 0, false, false, 0.5);
        runJson(bench.resolve(s + "-b02"), "p/m", 1, false, false);
        Driver.Plan plan = plan("harness-bench", Map.of("resume", s));
        assertTrue(plan.display().contains("2 of 3 batches to run"), plan.display());
        Recorder r = run(plan, c -> 0, c -> "");
        assertEquals(List.of("jllm-harness-bench --resume " + s + "-b02",
                "jllm-harness-bench --run-id " + s + "-b03 --id C --provider p --model m"), r.commands);
        assertTrue(r.log.stream().anyMatch(l -> l.contains(s + "-b01 finished, skipped")), r.log.toString());

        // a resume of one batch passes --resume only
        Recorder one = run(plan("harness-bench", Map.of("resume", s + "-b02")), c -> 0, c -> "");
        assertEquals(List.of("jllm-harness-bench --resume " + s + "-b02"), one.commands);
    }

    @Test
    void harnessBenchRefusesAnUnknownTask() throws Exception {
        Recorder r = run(plan("harness-bench", Map.of("ids", "A-1 nope")), c -> 0, c -> "");
        assertEquals(List.of(), r.commands);
        assertTrue(r.log.contains("ERROR: unknown task id: nope"), r.log.toString());
        assertTrue(r.log.contains("exit 2"));
    }

    @Test
    void harnessBenchBatchPlanning() {
        List<HarnessBenchDriver.Batch> batches = HarnessBenchDriver.planBatches("S", List.of("a", "b", "c", "d", "e", "f"), 5);
        assertEquals(List.of(new HarnessBenchDriver.Batch("S-b01", List.of("a", "b", "c", "d", "e")),
                new HarnessBenchDriver.Batch("S-b02", List.of("f"))), batches);
        assertEquals(List.of("--agent", "jllm", "--trials", "2"),
                HarnessBenchDriver.withoutSelection(List.of("--limit", "3", "--agent", "jllm", "--id", "x", "--trials", "2")));
    }

    @Test
    void costEstimateFromEarlierFinalRunsOfTheModel() throws Exception {
        Path bench = root.resolve("eval/results/harness-bench");
        String model = "anthropic/claude-haiku-5-5";
        assertEquals("# estimate: no earlier run of this model (" + model + ")", CostEstimate.line(bench, model, "jllm", false, 4));
        runJson(bench.resolve("run-a"), model, 0, false, false, 0.25, 0.75);
        runJson(bench.resolve("run-other"), "other/m", 0, false, false, 5.0);
        runJson(bench.resolve("run-open"), model, 1, false, false, 5.0);
        runJson(bench.resolve("run-fake"), model, 0, false, true, 5.0);
        runJson(bench.resolve("run-capped"), model, 0, true, false, 5.0);
        runJson(bench.resolve("run-free"), model, 0, false, false, 0.0, 0.0);
        assertEquals(new CostEstimate.Mean(0.5, 2), CostEstimate.mean(bench, model, "jllm").orElseThrow());
        assertTrue(CostEstimate.line(bench, model, "jllm", false, 4).startsWith("# estimate: ~2.00 USD for 4 task trial(s)"),
                CostEstimate.line(bench, model, "jllm", false, 4));
        assertTrue(CostEstimate.line(bench, model, "jllm", false, null).contains("0.5000 USD per task"));
        // the plan: 2 tasks x 3 trials
        String display = plan("harness-bench", Map.of("limit", "2", "trials", "3")).display();
        assertTrue(display.contains("# estimate: ~3.00 USD for 6 task trial(s)"), display);
        String swe = plan("swe-jllm", Map.of("limit", "2")).display();
        assertTrue(swe.contains("# estimate: no earlier run of this model (anthropic/claude-haiku-5-5)"), swe);
    }

    @Test
    void jllmEvalChecksTheEndpointsThenRunsMaven() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        List<String> keys = new ArrayList<>();
        server.createContext("/v1/models", exchange -> {
            keys.add(String.valueOf(exchange.getRequestHeaders().getFirst("x-api-key")));
            byte[] body = "{\"data\":[{\"id\":\"haiku\"},{\"id\":\"sonnet\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            Files.writeString(root.resolve("eval/presets/p.env"), "# comment\nTARGET_PROVIDER=anthropic\n"
                    + "TARGET_MODEL=haiku\nTARGET_BASE=" + base + "/\nJUDGE_MODEL=sonnet\nJUDGE_BASE=" + base + "\nTARGET_THINKING=\n");

            RunnerException noKey = assertThrows(RunnerException.class, () -> plan("jllm-eval", Map.of("preset", "p.env")));
            assertTrue(noKey.getMessage().contains("ANTHROPIC_API_KEY"));
            env.put("ANTHROPIC_API_KEY", "sk-test");

            Driver.Plan plan = plan("jllm-eval", Map.of("preset", "p.env", "TEST_GROUPS", "unit", "TRIALS", "3"));
            assertFalse(plan.display().contains("sk-test"));
            Recorder r = run(plan, c -> 0, c -> "");
            assertEquals(List.of("sk-test", "sk-test"), keys);
            assertEquals(1, r.commands.size());
            String mvn = r.commands.get(0);
            assertTrue(mvn.startsWith("mvn -B -ntp -f " + root.resolve("pom.xml") + " -Peval -pl eval/jllm-eval -am test -Dgroups=unit"), mvn);
            assertTrue(mvn.contains("-Deval.anthropic.baseUrl=" + base + " "), mvn);
            assertTrue(mvn.contains("-Deval.judge.anthropic.model=sonnet"), mvn);
            assertTrue(mvn.contains("-Drun.parallelism=20"), mvn);
            assertTrue(mvn.contains("-Deval.trials=3"), mvn);
            assertFalse(mvn.contains("thinking"), mvn);
            assertEquals("sk-test", r.envs.get(0).get("EVAL_ANTHROPIC_APIKEY"));
            assertEquals("sk-test", r.envs.get(0).get("EVAL_JUDGE_ANTHROPIC_APIKEY"));

            Recorder wrongModel = run(plan("jllm-eval", Map.of("preset", "p.env", "TARGET_MODEL", "opus")), c -> 0, c -> "");
            assertTrue(wrongModel.commands.isEmpty());
            assertTrue(wrongModel.log.contains("exit 1"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void jllmEvalRefusesKeysInPresetsAndMissingModels() throws IOException {
        Files.writeString(root.resolve("eval/presets/k.env"), "ANTHROPIC_API_KEY=x\n");
        assertThrows(RunnerException.class, () -> plan("jllm-eval", Map.of("preset", "k.env")));
        env.put("ANTHROPIC_API_KEY", "k");
        RunnerException e = assertThrows(RunnerException.class, () -> plan("jllm-eval", Map.of("preset", "none")));
        assertTrue(e.getMessage().contains("TARGET_MODEL"));
    }

    @Test
    void reportsRunInProcessWithoutCommands() throws Exception {
        Path swe = root.resolve("eval/results/swe");
        for (String batch : List.of("20261214-203617-b01", "20261214-203617-b02")) {
            Files.createDirectories(swe.resolve(batch));
            Files.writeString(swe.resolve(batch).resolve("run.json"), "{\"report\": {\"benchmark\": \"swe\", \"run_id\": \"" + batch
                    + "\", \"date\": \"2026-12-14T20:36:17\", \"model\": \"m\", \"commit\": \"c\", \"label\": \"Resolved\", \"rows\": ["
                    + "{\"task_id\": \"a\", \"passed\": true, \"outcome\": \"completed\"}, {\"task_id\": \"b\", \"passed\": false, \"outcome\": \"completed\"}]}}");
        }
        Recorder summaries = run(plan("reports", Map.of("action", "summaries")), c -> 0, c -> "");
        assertTrue(summaries.commands.isEmpty());
        assertTrue(Files.isRegularFile(swe.resolve("20261214-203617-b02/summary.md")));
        Recorder pages = run(plan("reports", Map.of("action", "pages")), c -> 0, c -> "");
        assertTrue(pages.log.contains("exit 0"), pages.log.toString());

        assertThrows(RunnerException.class, () -> plan("reports", Map.of("action", "record", "stamp", "../x")));
        Recorder total = run(plan("reports", Map.of("action", "total", "stamp", "20261214-203617")), c -> 0, c -> "");
        assertTrue(total.commands.isEmpty());
        assertTrue(Files.readString(swe.resolve("20261214-203617-total.md")).contains("TOTAL resolved: 2/4"));

        Recorder first = run(plan("reports", Map.of("action", "record", "stamp", "20261214-203617")), c -> 0, c -> "");
        Recorder again = run(plan("reports", Map.of("action", "record", "stamp", "20261214-203617")), c -> 0, c -> "");
        assertTrue(first.log.stream().anyMatch(l -> l.contains("recorded in eval/data")), first.log.toString());
        assertTrue(again.log.stream().anyMatch(l -> l.contains("already recorded")), again.log.toString());
        assertEquals(2, Files.readAllLines(root.resolve("eval/data/swe-bench.jsonl")).size()); // meta and the run
        assertTrue(Files.readString(root.resolve("eval/index.md")).contains("| swe-bench | 20261214-203617 |"));

        Recorder eval = run(plan("reports", Map.of("action", "jllm-eval")), c -> 0, c -> "");
        assertTrue(eval.log.contains("exit 0"));
    }

    @Test
    void llamaServerDownUsesTheHostAndTheEnvFile() throws Exception {
        assertThrows(RunnerException.class, () -> plan("llama-server", Map.of("action", "down")));
        Recorder r = run(plan("llama-server", Map.of("action", "down", "dockerHost", "gpu@10.0.0.5", "modelsDir", "/data")),
                c -> 0, c -> "Runtimes: io.containerd.runc.v2 nvidia runc");
        Path envFile = root.resolve("eval/jllm-eval/docker/strong.env");
        assertEquals(List.of("docker compose version", "docker info", "docker compose --env-file " + envFile + " down"), r.commands);
        assertEquals("ssh://gpu@10.0.0.5", r.envs.get(2).get("DOCKER_HOST"));
        assertEquals("/data", r.envs.get(2).get("MODELS_DIR"));
        assertEquals("/data/cache", r.envs.get(2).get("CACHE_DIR"));
    }
}
