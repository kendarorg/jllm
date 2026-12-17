package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.Tools;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Processes;
import org.kendar.llm.evalrunner.report.PyJson;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A whole fake harness-bench run of one task against a real Docker daemon: the images (built when missing), the agent
 * container with the jllm-cli jar and the JRE, upstream's mutation report and grader. Needs the daemon of
 * {@code DOCKER_HOST} (or the local one), the jllm-cli jar and the network (upstream clone, JRE, base images); enabled
 * with {@code JLLM_HARNESS_DOCKER_E2E=<task id>}. The results go to a temporary folder
 * ({@code JLLM_HARNESS_DOCKER_E2E_KEEP=<folder>} keeps a copy); the images stay.
 */
class HarnessDockerE2ETest {

    @TempDir
    Path results;

    @Test
    void fakeRunOfOneTaskIsGradedZero() throws Exception {
        String id = System.getenv("JLLM_HARNESS_DOCKER_E2E");
        assumeTrue(id != null && !id.isBlank(), "set JLLM_HARNESS_DOCKER_E2E=<task id> to run against a real daemon");
        Path repo = Path.of("").toAbsolutePath().getParent().getParent();
        Map<String, String> env = new HashMap<>(System.getenv());
        assumeTrue(Tools.find("docker", env).isPresent());
        Path cachedJre = repo.resolve("eval/results/_cache/OpenJDK21U-jre_x64_linux_hotspot_21.0.13.1_2.tar.gz");
        if (Files.isRegularFile(cachedJre)) {
            Files.createDirectories(results.resolve("_cache"));
            Files.copy(cachedJre, results.resolve("_cache").resolve(cachedJre.getFileName()));
        }
        List<String> log = new ArrayList<>();
        HarnessCli cli = new HarnessCli(repo, results, DockerCli::of, Trial::run);
        int exit = cli.main(HarnessCli.parse(List.of("--fake", "--id", id, "--run-id", "e2e", "--workers", "1")), env, line -> {
            log.add(line);
            System.out.println(line);
        });
        assertEquals(0, exit, String.join("\n", log));
        JsonNode run = PyJson.read(results.resolve("harness-bench/e2e/run.json"));
        JsonNode row = run.get("report").get("rows").get(0);
        assertEquals(id, row.get("task_id").asText());
        assertEquals("completed", row.get("outcome").asText());
        assertFalse(row.get("passed").asBoolean(), "an untouched workspace does not pass");
        assertTrue(row.get("error").isNull(), row.toString());
        Path trial = results.resolve("harness-bench/e2e/tasks/" + id + "/trial-1");
        JsonNode grade = PyJson.read(trial.resolve("grade.json"));
        assertTrue(grade.get("mutation").get("safe").asBoolean(), grade.toString());
        assertTrue(grade.has("outcome_score"));
        assertTrue(Files.size(trial.resolve("workspace.tar")) > 0);
        // nothing of the run is left on the daemon
        Processes.Result ps = Processes.run(List.of(Tools.find("docker", env).orElseThrow().toString(), "ps", "-a", "-q", "--filter",
                "name=jllm-hb-e2e"), env, null, null, Duration.ofMinutes(1));
        assertEquals("", ps.outText().strip());
        Processes.Result vols = Processes.run(List.of(Tools.find("docker", env).orElseThrow().toString(), "volume", "ls", "-q", "--filter",
                "name=jllm-hb-e2e"), env, null, null, Duration.ofMinutes(1));
        assertEquals("", vols.outText().strip());
        String keep = System.getenv("JLLM_HARNESS_DOCKER_E2E_KEEP");
        if (keep != null && !keep.isBlank()) {
            try (var s = Files.walk(results.resolve("harness-bench"))) {
                for (Path p : s.toList()) {
                    Path to = Path.of(keep).resolve(results.resolve("harness-bench").relativize(p).toString());
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(to);
                    } else {
                        Files.copy(p, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }
}
