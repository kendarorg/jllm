package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.agent.AgentRun;
import org.kendar.llm.evalrunner.docker.Tar;
import org.kendar.llm.evalrunner.run.JllmResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * One task trial: the agent in its own container on the seed workspace, then the final workspace (without the harness
 * state) graded by upstream's grader. Output files per trial under {@code tasks/<id>/trial-N/}: {@code cli-output.txt},
 * {@code jllm-result.json} (or {@code opencode-events.jsonl}, {@code mini-traj.json}), the proxy records, {@code workspace.tar},
 * {@code grade.json}.
 */
public final class Trial {

    /** The agent containers running now, removed when the run is stopped. */
    static final Set<Container> ACTIVE = ConcurrentHashMap.newKeySet();

    /** The PATH of the agent's commands in the agent image. */
    static final String PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    /**
     * What is shared by the trials of a run.
     *
     * @param setup      the agent runs ({@link AgentRun})
     * @param timeout    seconds per task; null: the task's own {@code timeout_sec}
     * @param reference  no agent: the known-good solution of the task is graded
     * @param network    the docker network of the agent containers; null: none
     * @param miniBundle the mini-SWE-agent bundle ({@code --agent mini}), else null
     * @param scoreSlots the grader containers that may run at once
     */
    public record Env(DockerCli docker, AgentRun.Setup setup, String agentImage, String graderImage, Integer timeout, String memory,
                      double cpus, boolean reference, String runTag, String network, Path miniBundle, Semaphore scoreSlots) {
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

    /** One trial of a task. */
    public static Result run(Env env, Task task, Path outDir, int trial) throws IOException {
        Files.createDirectories(outDir);
        byte[] seed = Tars.dirTar(task.seedDir(), "workspace");
        if (env.reference()) {
            return reference(env, task, outDir, seed);
        }
        int timeout = env.timeout() != null ? env.timeout() : task.timeoutSec();
        Container c = new Container(env.docker(), new DockerCli.ContainerSpec(env.agentImage(),
                Container.safeName("jllm-hb", env.runTag(), "t" + trial, task.taskId()), env.memory(), env.cpus(), 512, env.network(),
                Map.of("jllm-harness-bench", "1")));
        ACTIVE.add(c);
        String prompt = env.setup().fake() ? fakePrompt() : task.prompt();
        JllmResult cli = JllmResult.of("setup_failed", null);
        String stderr = "";
        byte[] workspace;
        byte[] runtime;
        long agentMs = 0;
        JsonNode proxy = null;
        try {
            c.start();
            c.put(Tar.raw(seed));
            c.put(new Tar().dir("runtime"));
            AgentRun.Outcome o = AgentRun.run(env.setup(), new AgentRun.Place("/workspace", List.of("/workspace", "/runtime"), "python3",
                    env.miniBundle(), PATH), c, prompt, timeout, outDir);
            cli = o.cli();
            stderr = o.stderr();
            agentMs = o.agentMs();
            proxy = o.proxy();
            if (o.error() != null) {
                return new Result(task.taskId(), cli, stderr, null, o.error(), agentMs, proxy);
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
