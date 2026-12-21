package org.kendar.llm.snapshot;

import org.junit.jupiter.api.BeforeAll;
import org.kendar.llm.harness.testsupport.docker.DockerEndpoints;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The contract on a real restic, run inside the {@code restic/restic} image through {@code docker exec -i} (the
 * workspace travels on standard input and output, so nothing is mounted); the repository is a folder of that
 * container. Skipped without a docker daemon or the docker command line.
 */
@Testcontainers
@RequiresDocker
class ResticSnapshotStoreTest extends SnapshotStoreContractTest {

    @Container
    static final GenericContainer<?> RESTIC = new GenericContainer<>("restic/restic:latest")
            .withCreateContainerCmdModifier(c -> c.withEntrypoint("sleep", "infinity"));

    private static final String KEY = SnapshotKeys.generate();
    private ResticSnapshotStore store;

    @org.junit.jupiter.api.Test
    void aRepositoryThatTheKeyDoesNotOpenIsNamedAsSuch() throws IOException {
        store(); // the repository exists, with KEY
        List<String> cmd = new ArrayList<>(List.of("docker"));
        cmd.addAll(DockerEndpoints.resolve().orElseThrow().cliArgs());
        cmd.addAll(List.of("exec", "-i", "-e", "RESTIC_REPOSITORY", "-e", "RESTIC_PASSWORD", RESTIC.getContainerId(), "restic"));
        var other = new ResticSnapshotStore("/tmp/repo", Map.of(), SnapshotKeys.of(SnapshotKeys.generate(), List.of()),
                new ResticRunner(cmd, Duration.ofMinutes(5)));
        IOException e = org.junit.jupiter.api.Assertions.assertThrows(IOException.class, other::initIfMissing);
        org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("does not open"), e.getMessage());
    }

    @BeforeAll
    static void dockerCli() {
        boolean cli;
        try {
            cli = new ProcessBuilder("docker", "--version").redirectErrorStream(true).start().waitFor() == 0;
        } catch (IOException e) {
            cli = false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cli = false;
        }
        assumeTrue(cli, "the docker command line is not installed");
    }

    @Override
    protected WorkspaceSnapshotStore store() throws IOException {
        if (store == null) {
            List<String> cmd = new ArrayList<>(List.of("docker"));
            cmd.addAll(DockerEndpoints.resolve().orElseThrow().cliArgs());
            cmd.addAll(List.of("exec", "-i", "-e", "RESTIC_REPOSITORY", "-e", "RESTIC_PASSWORD",
                    RESTIC.getContainerId(), "restic"));
            store = new ResticSnapshotStore("/tmp/repo", Map.of(), SnapshotKeys.of(KEY, List.of()),
                    new ResticRunner(cmd, Duration.ofMinutes(5))).initIfMissing();
        }
        return store;
    }
}
