package org.kendar.llm.harness.testsupport.docker;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class DockerEndpointsTest {

    @Test
    void dockerHostComesFirstThenLocalhostThenTheSocketOnLinux() {
        List<DockerEndpoints.Endpoint> all = DockerEndpoints.candidates(Map.of("DOCKER_HOST", "tcp://box:2376")::get, DockerEndpoints.Os.LINUX);
        assertEquals(List.of("DOCKER_HOST", "localhost", "socket"), all.stream().map(DockerEndpoints.Endpoint::source).toList());
        assertEquals("tcp://box:2376", all.get(0).uri());
        assertEquals(DockerEndpoints.LOCALHOST_TCP, all.get(1).uri());
        assertEquals(DockerEndpoints.UNIX_SOCKET, all.get(2).uri());
    }

    @Test
    void noSocketOnOtherPlatformsAndBlankDockerHostIsIgnored() {
        assertEquals(List.of("localhost"), DockerEndpoints.candidates(k -> null, DockerEndpoints.Os.OTHER).stream()
                .map(DockerEndpoints.Endpoint::source).toList());
        assertEquals(List.of("localhost", "socket"), DockerEndpoints.candidates(k -> " ", DockerEndpoints.Os.LINUX).stream()
                .map(DockerEndpoints.Endpoint::source).toList());
    }

    @Test
    void firstCandidateThatAnswersWinsAndIsProbedInOrder() {
        List<String> probed = new ArrayList<>();
        Optional<DockerEndpoints.Endpoint> r = DockerEndpoints.resolve(Map.of("DOCKER_HOST", "tcp://dead:1")::get, DockerEndpoints.Os.LINUX, u -> {
            probed.add(u);
            return !u.equals("tcp://dead:1");
        });
        assertEquals("localhost", r.orElseThrow().source());
        assertEquals(List.of("tcp://dead:1", DockerEndpoints.LOCALHOST_TCP), probed);
    }

    @Test
    void dockerHostThatAnswersShortCircuits() {
        List<String> probed = new ArrayList<>();
        Optional<DockerEndpoints.Endpoint> r = DockerEndpoints.resolve(Map.of("DOCKER_HOST", "tcp://box:1")::get, DockerEndpoints.Os.LINUX, u -> {
            probed.add(u);
            return true;
        });
        assertEquals("DOCKER_HOST", r.orElseThrow().source());
        assertEquals(List.of("tcp://box:1"), probed);
    }

    @Test
    void socketIsTheLastResortAndNothingAnsweringIsEmpty() {
        assertEquals("socket", DockerEndpoints.resolve(k -> null, DockerEndpoints.Os.LINUX, u -> u.startsWith("unix:")).orElseThrow().source());
        assertTrue(DockerEndpoints.resolve(k -> null, DockerEndpoints.Os.LINUX, u -> false).isEmpty());
        List<String> probed = new ArrayList<>();
        assertTrue(DockerEndpoints.resolve(k -> null, DockerEndpoints.Os.OTHER, u -> probed.add(u) && false).isEmpty());
        assertEquals(List.of(DockerEndpoints.LOCALHOST_TCP), probed, "the socket is not tried off Linux");
    }

    @Test
    void endpointHelpers() {
        DockerEndpoints.Endpoint e = new DockerEndpoints.Endpoint("tcp://10.0.0.5:2375", "DOCKER_HOST");
        assertEquals(List.of("-H", "tcp://10.0.0.5:2375"), e.cliArgs());
        assertEquals("10.0.0.5", e.publishedHost());
        assertEquals("127.0.0.1", new DockerEndpoints.Endpoint(DockerEndpoints.UNIX_SOCKET, "socket").publishedHost());
        ProcessBuilder pb = e.applyTo(new ProcessBuilder("docker"));
        assertEquals("tcp://10.0.0.5:2375", pb.environment().get("DOCKER_HOST"));
    }

    @Test
    void pongAcceptsALinuxDaemonAndATlsDaemonOnly() {
        assertTrue(DockerEndpoints.pong("HTTP/1.1 200 OK\r\n\r\n{\"Version\":\"27.0\",\"Os\":\"linux\",\"Arch\":\"amd64\"}"));
        assertTrue(DockerEndpoints.pong("HTTP/1.0 400 Bad"));
        assertFalse(DockerEndpoints.pong("HTTP/1.1 200 OK\r\n\r\n{\"Version\":\"27.0\",\"Os\":\"windows\"}"),
                "a daemon in Windows-containers mode cannot run the Linux images");
        assertFalse(DockerEndpoints.pong("HTTP/1.1 200 OK\r\n\r\nOK"));
        assertFalse(DockerEndpoints.pong("HTTP/1.1 404 Not"));
        assertFalse(DockerEndpoints.pong(""));
        assertFalse(DockerEndpoints.pong("SSH-2.0-OpenSSH"));
    }

    @Test
    void aSocketThatDoesNotSpeakHttpIsNotADaemonAndAPingIsAnswered() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            long t0 = System.nanoTime();
            assertFalse(DockerEndpoints.answers("tcp://127.0.0.1:" + silent.getLocalPort()), "accepts but never answers");
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000, "gives up quickly");
        }
        try (ServerSocket fake = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                try (var s = fake.accept()) {
                    s.getInputStream().read(new byte[64]);
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"Os\":\"linux\"}".getBytes());
                } catch (IOException ignored) {
                    // test ends
                }
            });
            t.setDaemon(true);
            t.start();
            assertTrue(DockerEndpoints.answers("tcp://127.0.0.1:" + fake.getLocalPort()));
        }
    }

    @Test
    void badOrMissingEndpointsDoNotAnswer() {
        assertFalse(DockerEndpoints.answers("not a uri"));
        assertFalse(DockerEndpoints.answers("unix:///definitely/not/here.sock"));
        assertFalse(DockerEndpoints.answers("tcp:///nohost"));
        assertFalse(DockerEndpoints.answers("tcp://127.0.0.1:1"));
    }

    @Test
    void windowsTriesTheDockerDesktopPipeLast() {
        List<DockerEndpoints.Endpoint> all = DockerEndpoints.candidates(k -> null, DockerEndpoints.Os.WINDOWS);
        assertEquals(List.of("localhost", "socket"), all.stream().map(DockerEndpoints.Endpoint::source).toList());
        assertEquals(DockerEndpoints.WINDOWS_PIPE, all.get(1).uri());
    }
}
