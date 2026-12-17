package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Processes;
import org.kendar.llm.evalrunner.docker.Tar;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Grading with upstream's grader image, from a workspace tar (no bind mounts: named volumes filled through a helper
 * container). The mutation report (protected paths, undeclared changes, symlinks) is made by upstream's own
 * {@code harnessbench.grading.oracle_contract}, run inside the grader image on the manifests of the seed and the final
 * workspace, and handed to the grader as {@code /grader-control/workspace-mutation.json}.
 */
public final class Grading {

    static final Duration GRADER_TIMEOUT = Duration.ofSeconds(330);
    static final List<String> VOLUMES = List.of("workspace", "runtime", "grader-control", "hidden");
    static final List<String> MUTATION_FIELDS = List.of("complete", "safe", "unexpected_created", "unexpected_modified",
            "unexpected_deleted", "protected_modified", "protected_deleted", "unsafe_entries");
    /** Reads {before, after, contract} from stdin, prints the report (upstream's functions, in the grader image). */
    static final String MUTATION_SCRIPT = "import json,sys\n"
            + "from harnessbench.grading import oracle_contract as oc\n"
            + "d=json.load(sys.stdin)\n"
            + "r=oc.workspace_mutation_report(d['before'],d['after'],contract=d['contract'],protected_paths=set(d['before']))\n"
            + "r['final_workspace_sha256']=oc.manifest_sha256(d['after'])\n"
            + "r['final_workspace_entry_count']=len(d['after'])\n"
            + "print(json.dumps(r))\n";

    /** Containers and volumes of the gradings running now, removed when the run is stopped. */
    static final Set<String[]> ACTIVE = ConcurrentHashMap.newKeySet();

    private Grading() {
    }

    /** The mutation report of upstream, computed in the grader image ({@code docker run -i --rm}). */
    static ObjectNode mutationReport(DockerCli docker, String image, Task task, ObjectNode before, ObjectNode after) {
        ObjectNode in = JsonNodeFactory.instance.objectNode();
        in.set("before", before);
        in.set("after", after);
        JsonNode contract = task.meta().get("mutation_contract");
        in.set("contract", contract == null ? JsonNodeFactory.instance.nullNode() : contract);
        byte[] body = PyJson.dumps(in).getBytes(StandardCharsets.UTF_8);
        Processes.Result r = docker.run(List.of("run", "-i", "--rm", "--network", "none", "--entrypoint", "python3", image,
                "-c", MUTATION_SCRIPT), Map.of(), out -> out.write(body), DockerCli.DEFAULT_TIMEOUT);
        if (r.exit() != 0) {
            throw new ContainerError("mutation report failed (exit " + r.exit() + "): " + tail(r.errText().strip(), 600));
        }
        try {
            List<String> lines = PyFmt.splitLines(r.outText().strip());
            return (ObjectNode) PyJson.MAPPER.readTree(lines.get(lines.size() - 1));
        } catch (IOException | RuntimeException e) {
            throw new ContainerError("mutation report unreadable: " + e.getMessage());
        }
    }

    static Map<String, String> graderEnv(Task task) throws IOException {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HARNESSBENCH_TASK_ID", task.taskId());
        ArrayNode artifacts = JsonNodeFactory.instance.arrayNode();
        task.requiredArtifacts().forEach(artifacts::add);
        env.put("HARNESSBENCH_REQUIRED_ARTIFACTS", PyJson.dumps(artifacts));
        env.put("HARNESSBENCH_MUTATION_REPORT", "workspace-mutation.json");
        env.put("HARNESSBENCH_ORACLE_MODULE", "");
        env.put("HARNESSBENCH_ORACLE_SPEC", "");
        env.put("HARNESSBENCH_OUTCOME_TEST", task.outcomeTest());
        env.put("HARNESSBENCH_CASES_JSON", task.casesJson());
        env.put("HARNESSBENCH_SEMANTIC_JUDGE_JSON", "");
        env.put("GIT_CONFIG_COUNT", "1");
        env.put("GIT_CONFIG_KEY_0", "safe.directory");
        env.put("GIT_CONFIG_VALUE_0", "*");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        return env;
    }

    /** Runs the grader on the final workspace; returns upstream's result object plus {@code mutation}. */
    static ObjectNode grade(DockerCli docker, String image, Task task, byte[] workspaceTar, ObjectNode before, ObjectNode after,
                            String runTag) {
        ObjectNode report = mutationReport(docker, image, task, before, after);
        String tag = "jllm-hb-" + runTag + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        Map<String, String> vols = new LinkedHashMap<>();
        VOLUMES.forEach(k -> vols.put(k, tag + "-" + k));
        String helper = tag + "-helper";
        String grader = tag + "-grader";
        String[] resources = {helper, grader, String.join("\n", vols.values())};
        ACTIVE.add(resources);
        try {
            for (String v : vols.values()) {
                docker.createVolume(v);
            }
            List<String> args = new ArrayList<>(List.of("run", "-d", "--name", helper, "--entrypoint", "sleep", "--user", "root",
                    "--network", "none"));
            vols.forEach((k, v) -> args.addAll(List.of("-v", v + ":/" + k + ":rw")));
            args.addAll(List.of(image, "600"));
            check(docker.run(args, Map.of(), null, DockerCli.DEFAULT_TIMEOUT), "cannot start the grader helper");
            docker.put(helper, Tar.raw(workspaceTar));
            docker.put(helper, Tar.raw(Tars.of(List.of("runtime"), Map.of())));
            docker.put(helper, Tar.raw(Tars.of(List.of(), Map.of("grader-control/workspace-mutation.json",
                    PyJson.dumps(report).getBytes(StandardCharsets.UTF_8)))));
            docker.put(helper, Tar.raw(Tars.hiddenTar(task.dir())));
            docker.removeContainer(helper);

            Map<String, String> env = graderEnv(task);
            List<String> create = new ArrayList<>(List.of("create", "--name", grader, "--user", "1000:1000", "--network", "none",
                    "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges:true", "--memory", "512m", "--cpus", "1",
                    "--pids-limit", "128", "--tmpfs", "/tmp:rw,noexec,nosuid,size=64m"));
            vols.forEach((k, v) -> create.addAll(List.of("-v", v + ":/" + k + ":ro")));
            env.keySet().forEach(n -> create.addAll(List.of("-e", n)));
            create.add(image);
            check(docker.run(create, env, null, DockerCli.DEFAULT_TIMEOUT), "cannot create the grader");
            int rc;
            String out;
            String err;
            try {
                check(docker.run(List.of("start", grader), Map.of(), null, DockerCli.DEFAULT_TIMEOUT), "cannot start the grader");
                Processes.Result waited = docker.run(List.of("wait", grader), Map.of(), null, GRADER_TIMEOUT);
                check(waited, "grader wait failed");
                rc = Integer.parseInt(waited.outText().strip());
                Processes.Result logs = docker.run(List.of("logs", grader), Map.of(), null, DockerCli.DEFAULT_TIMEOUT);
                out = logs.outText();
                err = logs.errText();
            } finally {
                docker.removeContainer(grader);
            }
            if (rc != 0) {
                throw new ContainerError("grader exited " + rc + ": " + tail(err.strip(), 600));
            }
            ObjectNode result;
            try {
                List<String> lines = PyFmt.splitLines(out.strip());
                result = (ObjectNode) PyJson.MAPPER.readTree(lines.get(lines.size() - 1));
            } catch (IOException | RuntimeException e) {
                throw new ContainerError("grading failed: " + e.getMessage());
            }
            ObjectNode mutation = result.putObject("mutation");
            MUTATION_FIELDS.forEach(k -> mutation.set(k, report.get(k)));
            return result;
        } catch (NumberFormatException | IOException e) {
            throw new ContainerError("grading failed: " + e.getMessage());
        } finally {
            remove(docker, resources);
            ACTIVE.remove(resources);
        }
    }

    private static void check(Processes.Result r, String what) {
        if (r.exit() != 0) {
            throw new ContainerError("grading failed: " + what + ": " + tail(r.errText().strip(), 600));
        }
    }

    /** Removes the helper and grader containers and the volumes of one grading (best effort). */
    static void remove(DockerCli docker, String[] resources) {
        for (String c : List.of(resources[0], resources[1])) {
            try {
                docker.removeContainer(c);
            } catch (ContainerError ignored) {
                // best effort
            }
        }
        for (String v : resources[2].split("\n")) {
            docker.removeVolume(v);
        }
    }

    private static String tail(String s, int n) {
        return s.length() > n ? s.substring(s.length() - n) : s;
    }

    /** {@code json.dumps(v, indent=2, sort_keys=True)}. */
    static String sortedJson(JsonNode v) {
        return PyJson.dumps(sorted(v), 2);
    }

    private static JsonNode sorted(JsonNode v) {
        if (v.isObject()) {
            List<String> keys = new ArrayList<>();
            for (Iterator<String> it = v.fieldNames(); it.hasNext(); ) {
                keys.add(it.next());
            }
            keys.sort(PyFmt.CODE_POINT_ORDER);
            ObjectNode o = JsonNodeFactory.instance.objectNode();
            keys.forEach(k -> o.set(k, sorted(v.get(k))));
            return o;
        }
        if (v.isArray()) {
            ArrayNode a = JsonNodeFactory.instance.arrayNode();
            v.forEach(x -> a.add(sorted(x)));
            return a;
        }
        return v;
    }
}
