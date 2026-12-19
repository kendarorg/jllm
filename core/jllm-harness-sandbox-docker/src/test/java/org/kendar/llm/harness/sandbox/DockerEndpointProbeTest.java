package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.HarnessConfig;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The reachability probe of a docker endpoint is bounded, and a hang is not asked again at once. */
class DockerEndpointProbeTest {

    /** A runner whose every command hangs until its timeout (as docker against a dead tcp host does). */
    private static final class HangingRunner implements DockerCommandRunner {
        final List<Duration> timeouts = new ArrayList<>();
        boolean hang = true;

        @Override
        public Result run(List<String> argv, Duration timeout) {
            timeouts.add(timeout);
            return hang ? new Result("", "", -1, true) : new Result("25.0", "", 0, false);
        }

        @Override
        public Process start(List<String> argv) throws IOException {
            throw new IOException("not used");
        }
    }

    @Test
    void probeUsesAShortTimeoutAndAHangIsRememberedBriefly() {
        HangingRunner runner = new HangingRunner();
        DockerEndpoint ep = new DockerEndpoint(HarnessConfig.defaults(), runner, "tcp://10.255.255.1:2375", true);
        SandboxUnavailableException e = assertThrows(SandboxUnavailableException.class, ep::reachable);
        assertTrue(e.getMessage().contains("did not answer"), e.getMessage());
        assertEquals(List.of(DockerEndpoint.PROBE_TIMEOUT), runner.timeouts);
        assertTrue(DockerEndpoint.PROBE_TIMEOUT.compareTo(Duration.ofSeconds(15)) <= 0);

        assertThrows(SandboxUnavailableException.class, ep::reachable);
        assertThrows(SandboxUnavailableException.class, ep::reachable);
        assertEquals(1, runner.timeouts.size(), "the hang is not probed again within the memory window");
    }

    @Test
    void aDaemonThatComesBackIsFoundOnceTheWindowIsOver() throws Exception {
        HangingRunner runner = new HangingRunner();
        DockerEndpoint ep = new DockerEndpoint(HarnessConfig.defaults(), runner, "tcp://x:2375", true);
        assertThrows(SandboxUnavailableException.class, ep::reachable);
        runner.hang = false;
        var field = DockerEndpoint.class.getDeclaredField("probeFailedAt");
        field.setAccessible(true);
        field.setLong(ep, System.currentTimeMillis() - DockerEndpoint.PROBE_FAILURE_MILLIS - 1);
        ep.reachable();
        ep.reachable();
        assertEquals(2, runner.timeouts.size(), "verified: no more probes");
    }

    /** A runner whose daemon answers the version probe with the given version and OS. */
    private static DockerCommandRunner answering(String versionAndOs) {
        return new DockerCommandRunner() {
            @Override
            public Result run(List<String> argv, Duration timeout) {
                return new Result(versionAndOs + "\n", "", 0, false);
            }

            @Override
            public Process start(List<String> argv) throws IOException {
                throw new IOException("not used");
            }
        };
    }

    @Test
    void anEngineInWindowsContainersModeIsUnavailableALinuxOneIsUsed() throws Exception {
        DockerEndpoint windows = new DockerEndpoint(HarnessConfig.defaults(), answering("27.5.1 windows"), null, false);
        SandboxUnavailableException e = assertThrows(SandboxUnavailableException.class, windows::reachable);
        assertTrue(e.getMessage().contains("Linux containers"), e.getMessage());
        new DockerEndpoint(HarnessConfig.defaults(), answering("27.5.1 linux"), null, false).reachable();
    }
}
