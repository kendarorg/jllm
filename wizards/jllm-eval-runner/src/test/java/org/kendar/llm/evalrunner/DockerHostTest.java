package org.kendar.llm.evalrunner;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DockerHostTest {

    @Test
    void candidatesStartWithDockerHostThenTheLocalDaemon() {
        List<String> unix = DockerHost.candidates(Map.of("DOCKER_HOST", " tcp://h:2375 "), false, "/home/u");
        assertEquals(List.of("tcp://h:2375", DockerHost.LOCALHOST_TCP, DockerHost.UNIX_SOCKET,
                "unix:///home/u/.docker/run/docker.sock", "unix:///home/u/.docker/desktop/docker.sock"), unix);
        List<String> windows = DockerHost.candidates(Map.of(), true, "C:\\Users\\u");
        assertEquals(List.of(DockerHost.NPIPES.get(0), DockerHost.NPIPES.get(1), DockerHost.LOCALHOST_TCP), windows);
        assertEquals(List.of(DockerHost.LOCALHOST_TCP, DockerHost.NPIPES.get(0), DockerHost.NPIPES.get(1)),
                DockerHost.candidates(Map.of("DOCKER_HOST", DockerHost.LOCALHOST_TCP), true, "h"));
    }

    @Test
    void selectTakesTheFirstReachableAndReportsTheSkippedOnes() {
        List<String> tried = List.of("tcp://down:2375", DockerHost.LOCALHOST_TCP, DockerHost.UNIX_SOCKET);
        DockerHost.Selection s = DockerHost.select(tried, Set.of(DockerHost.LOCALHOST_TCP, DockerHost.UNIX_SOCKET)::contains);
        assertEquals(DockerHost.LOCALHOST_TCP, s.host());
        assertTrue(s.warning().contains("tcp://down:2375 is not reachable"), s.warning());
        assertNull(DockerHost.select(tried, u -> true).warning());
        DockerHost.NotReachable none = assertThrows(DockerHost.NotReachable.class, () -> DockerHost.select(tried, u -> false));
        assertTrue(none.getMessage().contains(DockerHost.UNIX_SOCKET + " is not reachable"), none.getMessage());
    }

    @Test
    void reachableProbesTcpAndTrustsSsh() throws IOException {
        int port;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = server.getLocalPort();
            assertTrue(DockerHost.reachable("tcp://127.0.0.1:" + port));
        }
        assertFalse(DockerHost.reachable("tcp://127.0.0.1:" + port));
        assertFalse(DockerHost.reachable("unix:///no/such/docker.sock"));
        assertFalse(DockerHost.reachable("npipe:////./pipe/no_such_jllm_pipe"));
        assertTrue(DockerHost.reachable("ssh://user@h"));
        assertFalse(DockerHost.reachable(""));
    }
}
