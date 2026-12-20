package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.Tools;
import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.report.DatasetIds;
import org.kendar.llm.evalrunner.report.PyJson;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import java.util.List;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The whole jllm SWE-bench run against a real Docker daemon: fake gold (resolved by the official harness) and fake noop
 * (unresolved) on one instance. Needs the daemon of {@code DOCKER_HOST} (or the local one), the jllm-cli jar, uv and the
 * network (dataset rows, maybe the image); enabled with {@code JLLM_SWE_DOCKER_E2E=<instance id>}. The instance image
 * is kept (no pruning).
 */
class SweDockerE2ETest {

    @TempDir
    Path results;

    @Test
    void fakeGoldResolvesAndNoopDoesNot() throws Exception {
        String id = System.getenv("JLLM_SWE_DOCKER_E2E");
        assumeTrue(id != null && !id.isBlank(), "set JLLM_SWE_DOCKER_E2E=<instance id> to run against a real daemon");
        Path repo = Path.of("").toAbsolutePath().getParent().getParent();
        java.util.Map<String, String> env = new java.util.HashMap<>(System.getenv());
        Path cachedJre = repo.resolve("eval/results/_cache/OpenJDK21U-jre_x64_linux_hotspot_21.0.13.1_2.tar.gz");
        if (Files.isRegularFile(cachedJre)) {
            Files.createDirectories(results.resolve("_cache"));
            Files.copy(cachedJre, results.resolve("_cache").resolve(cachedJre.getFileName()));
        }
        assumeTrue(Tools.find("docker", env).isPresent());
        DockerCli docker = DockerCli.of(env);
        DockerCli.DaemonInfo info = docker.connect();
        docker.checkNetworkExists("bridge");
        org.junit.jupiter.api.Assertions.assertThrows(org.kendar.llm.evalrunner.docker.ContainerError.class,
                () -> docker.checkInternalNetwork("bridge"));
        System.out.println("free disk of the Docker root: " + docker.freeDiskGb(info.root()) + " GB");
        assertTrue(docker.imageExists(SweRunner.imageKey(id)) || !docker.imageExists("no/such:image"));
        List<String> log = new ArrayList<>();
        SweCli cli = new SweCli(repo, results, DockerCli::of, new DatasetIds(results)::select, url -> { },
                SweRunner::runInstance, (e, l) -> SweScorer.process(repo, e, l), 1000, 100);

        int gold = cli.main(SweCli.parse(List.of("--fake", "--id", id, "--run-id", "gold", "--no-prune-images", "--score-workers", "1")),
                env, line -> {
                    log.add(line);
                    System.out.println(line);
                });
        assertEquals(0, gold, String.join("\n", log));
        JsonNode run = PyJson.read(results.resolve("swe/gold/run.json"));
        assertTrue(run.get("scored").asBoolean());
        assertEquals("resolved", run.get("rows").get(0).get("resolution").asText());
        assertEquals("Resolved", run.get("report").get("label").asText());
        assertTrue(run.get("rows").get(0).get("patch_bytes").asLong() > 0);

        int noop = cli.main(SweCli.parse(List.of("--fake", "noop", "--id", id, "--run-id", "noop", "--no-prune-images")), env,
                System.out::println);
        assertEquals(0, noop);
        JsonNode empty = PyJson.read(results.resolve("swe/noop/run.json"));
        assertEquals("unresolved", empty.get("rows").get(0).get("resolution").asText());
        assertEquals(0, empty.get("rows").get(0).get("patch_bytes").asLong());
        String keep = System.getenv("JLLM_SWE_DOCKER_E2E_KEEP");
        if (keep != null && !keep.isBlank()) {
            copy(results.resolve("swe"), Path.of(keep));
        }
    }

    private static void copy(Path from, Path to) throws Exception {
        try (var s = Files.walk(from)) {
            for (Path p : s.toList()) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(t);
                } else {
                    Files.copy(p, t, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
