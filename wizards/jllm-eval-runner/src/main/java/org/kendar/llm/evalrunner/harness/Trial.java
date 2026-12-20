package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.docker.Jre;
import org.kendar.llm.evalrunner.docker.Tar;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.run.JllmResult;
import org.kendar.llm.evalrunner.swe.OpenCode;
import org.kendar.llm.evalrunner.swe.SweRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * One task trial: the agent in its own container on the seed workspace, then the final workspace (without the harness
 * state) graded by upstream's grader. Output files per trial under {@code tasks/<id>/trial-N/}: {@code cli-output.txt},
 * {@code jllm-result.json} (or {@code opencode-events.jsonl}, {@code mini-traj.json}), {@code workspace.tar},
 * {@code grade.json}.
 */
public final class Trial {

    /** The agent containers running now, removed when the run is stopped. */
    static final Set<Container> ACTIVE = ConcurrentHashMap.newKeySet();

    /**
     * What is shared by the trials of a run.
     *
     * @param timeout    seconds per task; null: the task's own {@code timeout_sec}
     * @param keys       name to value, from the runner's environment; never written anywhere
     * @param reference  no agent: the known-good solution of the task is graded
     * @param opencode   the opencode release archive ({@code --agent opencode}), else null
     * @param scoreSlots the grader containers that may run at once
     */
    public record Env(DockerCli docker, Path jar, Path settings, Jre jre, String agentImage, String graderImage,
                      Map<String, String> keys, String provider, String model, String baseUrl, Tuning tuning,
                      Integer timeout, String memory, double cpus, String xmx, boolean fake, boolean reference,
                      Map<String, Double> pricing, String runTag, String agent, Path opencode, Semaphore scoreSlots) {

        /** The base URL the harness talks to: the trial's model proxy. */
        String harnessUrl() {
            return fake ? "http://127.0.0.1:" + ModelProxy.PORT : ModelProxy.harnessUrl(ModelProxy.upstream(provider, baseUrl));
        }
    }

    /**
     * @param grade   upstream's result object, null when not graded
     * @param error   infrastructure failure (not a score)
     * @param agentMs how long the agent worked, timed here the same way for every harness
     * @param proxy   the summary of the trial's model proxy; null without one (fake, reference, setup failure)
     */
    public record Result(String taskId, JllmResult cli, String stderr, ObjectNode grade, String error, long agentMs,
                         JsonNode proxy) {

        public Double score() {
            return grade == null ? null : grade.path("outcome_score").asDouble(0.0);
        }

        public Boolean passed() {
            return grade == null ? null : truthy(grade.get("task_success"));
        }

        private static boolean truthy(JsonNode v) {
            return v != null && !v.isNull() && (v.isBoolean() ? v.booleanValue() : v.isNumber() ? v.asDouble() != 0
                    : v.isTextual() ? !v.textValue().isEmpty() : !v.isEmpty());
        }
    }

    /** Runs one trial; never throws for a failing agent or grader (the failure is in the result). */
    @FunctionalInterface
    public interface Runner {
        Result run(Env env, Task task, Path outDir, int trial) throws IOException;
    }

    private Trial() {
    }

    /** No model: one canned reply and stop (proves the plumbing and the zero score of an untouched workspace). */
    static String fakePrompt() {
        return "!cannedlist [{\"text\":\"ok\",\"stopReason\":\"end_turn\"},{\"text\":\"done\",\"stopReason\":\"end_turn\"}]";
    }

    private static void prepare(Container c, List<String> extraDirs) {
        String extra = String.join(" ", extraDirs.stream().map(d -> "/" + d).toList());
        Exec r = c.sh("chmod -R a+rwX /jllm/out /jllm/home /runtime /workspace " + extra
                + " && chown -R 1000:1000 /workspace /runtime /jllm/out /jllm/home " + extra, Duration.ofSeconds(120));
        if (r.rc() == null || r.rc() != 0) {
            throw new ContainerError("prepare failed: " + PyFmt.strip(r.err()).substring(0, Math.min(300, PyFmt.strip(r.err()).length())));
        }
    }

    private static Tar dirs(String... names) {
        Tar t = new Tar();
        for (String n : names) {
            t.dir(n);
        }
        return t;
    }

    private static void startProxy(Env env, Container c) {
        if (!env.fake()) {
            ModelProxy.start(c, ModelProxy.upstream(env.provider(), env.baseUrl()), env.tuning());
        }
    }

    static Exec runJllm(Env env, Container c, byte[] seed, String prompt, int timeout) {
        Tar tar = dirs("jllm", "jllm/out", "jllm/home", "runtime")
                .file("jllm/jllm-cli.jar", env.jar())
                .file("jllm/settings.json", env.settings())
                .file("jllm/prompt.txt", prompt.getBytes(StandardCharsets.UTF_8));
        env.jre().addTo(tar, "jllm");
        c.put(tar);
        env.jre().install(c, "jllm");
        c.put(Tar.raw(seed));
        prepare(c, List.of());
        startProxy(env, c);
        List<String> args = new ArrayList<>(List.of("--trust-project", "--mode", "auto", "--sandbox", "none", "--workdir", "/workspace",
                "--settings", "/jllm/settings.json", "--max-turns", Integer.toString(env.tuning().maxTurns()), "--timeout",
                Integer.toString(timeout), "--json-result", "/jllm/out/result.json"));
        if (env.fake()) {
            args.addAll(List.of("--provider", "fake"));
        } else {
            args.addAll(List.of("--provider", env.provider() == null ? "" : env.provider(), "--model", env.model() == null ? "" : env.model()));
            args.addAll(List.of("--base-url", env.harnessUrl(), "--thinking", env.tuning().thinking(),
                    "--max-tokens", Integer.toString(env.tuning().maxOutput()), "--context-tokens", Integer.toString(env.tuning().context()),
                    "--temperature", PyFmt.floatRepr(env.tuning().temperature())));
        }
        env.pricing().forEach((k, v) -> args.addAll(List.of("--pricing." + k + "-per-million", PyFmt.floatRepr(v))));
        List<String> cmd = new ArrayList<>(List.of("/jllm/jre/bin/java", "-Xmx" + env.xmx(), "-Djllm.home=/jllm/home",
                "-Duser.home=/jllm/home", "-jar", "/jllm/jllm-cli.jar"));
        cmd.addAll(args);
        Map<String, String> cenv = new LinkedHashMap<>();
        cenv.put("HOME", "/jllm/home");
        cenv.put("LANG", "C.UTF-8");
        cenv.put("PYTHONDONTWRITEBYTECODE", "1");
        cenv.put("GIT_TERMINAL_PROMPT", "0");
        cenv.put("GIT_CONFIG_GLOBAL", "/jllm/home/gitconfig");
        for (String name : SweRunner.keyEnvNames(env.provider(), List.of())) {
            if (env.keys().containsKey(name)) {
                cenv.put(name, env.keys().get(name));
            }
        }
        Exec ex = c.sh(SweRunner.cliScript(cmd, "/jllm/prompt.txt"), cenv, Duration.ofSeconds(timeout + 90L), "/workspace", "1000");
        if (ex.rc() == null) {
            c.sh("pkill -f jllm-cli.jar", Duration.ofSeconds(30));
        }
        return ex;
    }

    static Exec runOpencode(Env env, Container c, byte[] seed, String prompt, int timeout) {
        c.put(dirs("jllm", "jllm/out", "jllm/home", "runtime", "opencode", "opencode/home")
                .file("opencode/prompt.txt", prompt.getBytes(StandardCharsets.UTF_8)));
        OpenCode.installBinary(c, env.opencode());
        c.put(Tar.raw(seed));
        prepare(c, List.of("opencode"));
        startProxy(env, c);
        String model = env.model() == null ? "" : env.model();
        ObjectNode cfg = Agents.opencodeConfig(env.provider(), model, env.harnessUrl(), env.tuning());
        Exec ex = c.sh(Agents.opencodeCommand(model), Agents.opencodeEnv(cfg, env.keys()),
                Duration.ofSeconds(timeout + 90L), "/workspace", "1000");
        if (ex.rc() == null) {
            c.sh("pkill -f /opencode/opencode", Duration.ofSeconds(30));
        }
        return ex;
    }

    static Exec runMini(Env env, Container c, byte[] seed, String prompt, int timeout) {
        c.put(dirs("jllm", "jllm/out", "jllm/home", "runtime", "mini", "mini/home", "mini/home/cfg")
                .file("mini/task.txt", prompt.getBytes(StandardCharsets.UTF_8)));
        c.put(Tar.raw(seed));
        prepare(c, List.of("mini"));
        startProxy(env, c);
        Exec ex = c.sh(Agents.miniCommand(env.provider(), env.model() == null ? "" : env.model(), env.harnessUrl(), env.tuning()),
                Agents.miniEnv(env.provider(), env.keys()), Duration.ofSeconds(timeout + 90L), "/workspace", "1000");
        if (ex.rc() == null) {
            c.sh("pkill -f bin/mini", Duration.ofSeconds(30));
        }
        return ex;
    }

    /** The result of an agent that writes no result file: outcome from the exit code, usage from its events or trajectory. */
    static JllmResult tokensResult(Exec ex, ObjectNode tok) {
        String outcome = ex.rc() == null ? JllmResult.MISSING : ex.rc() == 0 ? "completed" : "exit_" + ex.rc();
        return new JllmResult(outcome, null, tok.path("steps").asLong(0), 0, new JllmResult.Usage(tok.path("input").asLong(0),
                tok.path("output").asLong(0), tok.path("cache_read").asLong(0), tok.path("cache_creation").asLong(0),
                tok.path("reasoning").asLong(0)), 0.0,
                List.of(), 0, null);
    }

    /** One trial of a task. */
    public static Result run(Env env, Task task, Path outDir, int trial) throws IOException {
        Files.createDirectories(outDir);
        byte[] seed = Tars.dirTar(task.seedDir(), "workspace");
        if (env.reference()) {
            return reference(env, task, outDir, seed);
        }
        int timeout = env.timeout() != null ? env.timeout() : task.timeoutSec();
        Container c = new Container(env.docker(), new DockerCli.ContainerSpec(env.agentImage(),
                Container.safeName("jllm-hb", env.runTag(), "t" + trial, task.taskId()), env.memory(), env.cpus(), 512, "bridge",
                Map.of("jllm-harness-bench", "1")));
        ACTIVE.add(c);
        String prompt = env.fake() ? fakePrompt() : task.prompt();
        JllmResult cli = JllmResult.of("setup_failed", null);
        String stderr = "";
        byte[] workspace;
        byte[] runtime;
        long agentMs = 0;
        JsonNode proxy = null;
        try {
            c.start();
            long t0 = System.nanoTime();
            Exec ex = switch (env.agent()) {
                case "opencode" -> runOpencode(env, c, seed, prompt, timeout);
                case "mini" -> runMini(env, c, seed, prompt, timeout);
                default -> runJllm(env, c, seed, prompt, timeout);
            };
            agentMs = (System.nanoTime() - t0) / 1_000_000L;
            if ("opencode".equals(env.agent())) {
                String events = text(c.read(Agents.OC_EVENTS));
                Files.writeString(outDir.resolve("opencode-events.jsonl"), events, StandardCharsets.UTF_8);
                cli = tokensResult(ex, OpenCode.parseEvents(events));
            } else if ("mini".equals(env.agent())) {
                String traj = text(c.read(Agents.MINI_TRAJ));
                Files.writeString(outDir.resolve("mini-traj.json"), traj, StandardCharsets.UTF_8);
                cli = tokensResult(ex, Agents.parseTraj(traj));
            } else {
                byte[] raw = c.read("/jllm/out/result.json");
                if (raw != null) {
                    Files.write(outDir.resolve("jllm-result.json"), raw);
                }
                cli = JllmResult.read(outDir.resolve("jllm-result.json"));
            }
            stderr = ex.err();
            Files.writeString(outDir.resolve("cli-output.txt"), ex.out() + "\n--- stderr ---\n" + ex.err(), StandardCharsets.UTF_8);
            if (ex.rc() == null && JllmResult.MISSING.equals(cli.outcome())) {
                cli = JllmResult.of("timeout", "hard timeout");
            } else if (!cli.completed() && cli.error() == null && ex.rc() != null && ex.rc() != 0) {
                cli = cli.withOutcome(cli.outcome(), JllmResult.exitCodeMeaning(ex.rc()));
            }
            if (!env.fake()) {
                proxy = ModelProxy.collect(c, outDir);
                String wrong = ModelProxy.mismatch(proxy, Files.readString(outDir.resolve("proxy-calls.jsonl")));
                if (wrong != null) {
                    return new Result(task.taskId(), cli, stderr, null, wrong, agentMs, proxy);
                }
            }
            workspace = Tars.dropHarnessState(env.docker().archive(c.name(), "/workspace"));
            runtime = Tars.plainTree(env.docker().archive(c.name(), "/runtime"));
        } catch (ContainerError | IOException | IllegalArgumentException e) {
            return new Result(task.taskId(), cli, stderr, null, "agent stage: " + e.getMessage(), agentMs, proxy);
        } finally {
            try {
                c.remove();
            } catch (ContainerError ignored) {
                // best effort
            }
            ACTIVE.remove(c);
        }
        Files.write(outDir.resolve("workspace.tar"), workspace);
        Files.write(outDir.resolve("runtime.tar"), runtime);
        return grade(env, task, outDir, seed, workspace, runtime, cli, stderr, agentMs, proxy);
    }

    /** No agent: the seed with the task's known-good solution on top is graded as the final workspace. */
    static Result reference(Env env, Task task, Path outDir, byte[] seed) throws IOException {
        JllmResult cli = JllmResult.of("reference", null);
        if (task.referenceDir() == null) {
            return new Result(task.taskId(), cli, "", null, "the task ships no tests/reference", 0, null);
        }
        byte[] workspace = Tars.overlayTar(task.seedDir(), task.referenceDir(), "workspace");
        Files.write(outDir.resolve("workspace.tar"), workspace);
        return grade(env, task, outDir, seed, workspace, Tars.of(List.of("runtime"), Map.of()), cli, "", 0, null);
    }

    private static Result grade(Env env, Task task, Path outDir, byte[] seed, byte[] workspace, byte[] runtime, JllmResult cli,
                                String stderr, long agentMs, JsonNode proxy) throws IOException {
        ObjectNode grade;
        try {
            env.scoreSlots().acquire();
            try {
                grade = Grading.grade(env.docker(), env.graderImage(), task, workspace, runtime, Tars.manifest(seed, "workspace"),
                        Tars.manifest(workspace, "workspace"), env.runTag());
            } finally {
                env.scoreSlots().release();
            }
        } catch (ContainerError e) {
            return new Result(task.taskId(), cli, stderr, null, "grader: " + e.getMessage(), agentMs, proxy);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(task.taskId(), cli, stderr, null, "grader: interrupted", agentMs, proxy);
        }
        Files.writeString(outDir.resolve("grade.json"), Grading.sortedJson(grade), StandardCharsets.UTF_8);
        return new Result(task.taskId(), cli, stderr, grade, null, agentMs, proxy);
    }

    private static String text(byte[] b) {
        return b == null ? "" : new String(b, StandardCharsets.UTF_8);
    }

    /** Removes the agent containers and the gradings of the running trials (a stopped run). */
    static void removeActive(DockerCli docker) {
        for (Container c : List.copyOf(ACTIVE)) {
            try {
                c.remove();
            } catch (RuntimeException ignored) {
                // best effort
            }
        }
        for (String[] g : List.copyOf(Grading.ACTIVE)) {
            Grading.remove(docker, g);
        }
    }
}
