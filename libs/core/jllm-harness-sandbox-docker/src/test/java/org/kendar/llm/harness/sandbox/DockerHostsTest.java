package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DockerHostsTest {

    @TempDir
    Path tmp;

    @Test
    void localDaemonHostsAreNotRemote() {
        for (String h : new String[]{null, "", "unix:///var/run/docker.sock", "npipe:////./pipe/docker_engine",
                "tcp://localhost:2375", "tcp://127.0.0.1:2375", "tcp://[::1]:2375"}) {
            assertFalse(DockerHosts.isRemote(h), String.valueOf(h));
        }
    }

    @Test
    void otherHostsAreRemote() {
        for (String h : new String[]{"tcp://192.168.1.45:2375", "ssh://user@build-box", "tcp://docker.example.org:2376"}) {
            assertTrue(DockerHosts.isRemote(h), h);
        }
    }

    @Test
    void contextEndpointIsReadOnceAndUnreadableMeansLocal() {
        List<List<String>> calls = new ArrayList<>();
        DockerCommandRunner ctx = (argv, t) -> {
            calls.add(argv);
            return new DockerCommandRunner.Result("ssh://user@build-box\n", "", 0, false);
        };
        assertEquals("ssh://user@build-box", DockerHosts.contextHost(ctx, "docker"));
        assertEquals(List.of("docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"), calls.get(0));
        DockerCommandRunner broken = (argv, t) -> {
            throw new IOException("no docker");
        };
        assertNull(DockerHosts.contextHost(broken, "docker"));
        DockerCommandRunner failing = (argv, t) -> new DockerCommandRunner.Result("", "no", 1, false);
        assertNull(DockerHosts.contextHost(failing, "docker"));
    }

    @Test
    void endpointUsesTheContextWhenDockerHostIsUnsetAndDockerHostWinsOtherwise() {
        int[] contextCalls = {0};
        DockerCommandRunner runner = (argv, t) -> {
            if (argv.get(1).equals("context")) {
                contextCalls[0]++;
                return new DockerCommandRunner.Result("tcp://10.0.0.9:2375\n", "", 0, false);
            }
            return new DockerCommandRunner.Result("", "", 0, false);
        };
        HarnessConfig config = HarnessConfig.defaults();
        DockerEndpoint viaContext = new DockerEndpoint(config, runner, null, false);
        assertTrue(viaContext.remoteDaemon());
        assertTrue(viaContext.remoteDaemon());
        assertEquals(1, contextCalls[0], "the context is read once");
        DockerEndpoint viaEnv = new DockerEndpoint(config, runner, "unix:///var/run/docker.sock", false);
        assertFalse(viaEnv.remoteDaemon());
        assertEquals(1, contextCalls[0]);
    }

    @Test
    void overrideEndpointPassesTheHostToDocker() {
        DockerEndpoint ep = new DockerEndpoint(HarnessConfig.defaults(), (a, t) -> null, "tcp://10.0.0.9:2375", true);
        assertEquals(List.of("docker", "-H", "tcp://10.0.0.9:2375", "ps"), ep.argv("ps"));
        assertEquals("tcp://10.0.0.9:2375", ep.key());
        DockerEndpoint main = new DockerEndpoint(HarnessConfig.defaults(), (a, t) -> null, "tcp://x:1", false);
        assertEquals(List.of("docker", "ps"), main.argv("ps"));
        assertEquals("default", main.key());
    }

    @Test
    void mountSourceIsAbsoluteWithForwardSlashes() {
        String s = DockerHosts.mountSource(tmp.resolve("a").resolve("b"));
        assertFalse(s.contains("\\"), s);
        assertTrue(s.endsWith("/a/b"), s);
        assertTrue(Path.of(s).isAbsolute() || s.matches("[A-Za-z]:/.*"), s);
    }

    @Test
    void requireRefusesARemoteDaemonUnlessAllowed() {
        DockerCommandRunner ok = (argv, t) -> new DockerCommandRunner.Result("25.0", "", 0, false);
        DockerEndpoint remote = new DockerEndpoint(HarnessConfig.defaults(), ok, "tcp://192.168.1.45:2375", false);
        SandboxUnavailableException e = assertThrows(SandboxUnavailableException.class, remote::require);
        assertTrue(e.getMessage().contains("--docker-remote"), e.getMessage());
        Duration unused = DockerEndpoint.CONTROL_TIMEOUT;
        assertNotNull(unused);
    }

    @Test
    void windowsDrivePathsKeepTheDriveWithForwardSlashes() {
        assertEquals("C:/Data/Dev/jllm", DockerHosts.mountSource("C:\\Data\\Dev\\jllm", false));
        assertEquals("D:/p q/r", DockerHosts.mountSource("d:\\p q\\r", false), "drive letter upper-cased, spaces kept");
        assertEquals("C:/", DockerHosts.mountSource("C:\\", false));
        assertEquals("C:/Data/x", DockerHosts.mountSource("C:/Data/x", false));
    }

    @Test
    void wslSharesSeenFromWindowsBecomeTheLinuxPath() {
        assertEquals("/home/u/proj", DockerHosts.mountSource("\\\\wsl$\\Ubuntu\\home\\u\\proj", false));
        assertEquals("/home/u/proj", DockerHosts.mountSource("\\\\wsl.localhost\\Ubuntu-22.04\\home\\u\\proj", false));
        assertEquals("/", DockerHosts.mountSource("\\\\wsl$\\Ubuntu", false));
    }

    @Test
    void wslPathsUnderMntPassAsIsForDockerDesktopWslIntegration() {
        assertEquals("/mnt/c/Data/Dev/jllm", DockerHosts.mountSource("/mnt/c/Data/Dev/jllm", false));
        assertEquals("/home/u/proj", DockerHosts.mountSource("/home/u/proj", false));
    }

    @Test
    void macOsFirmlinkAliasesPointUnderPrivateWhichDockerDesktopShares() {
        assertEquals("/private/tmp/x", DockerHosts.mountSource("/tmp/x", true));
        assertEquals("/private/var/folders/ab/T/x", DockerHosts.mountSource("/var/folders/ab/T/x", true));
        assertEquals("/private/etc", DockerHosts.mountSource("/etc", true));
        assertEquals("/Users/me/proj", DockerHosts.mountSource("/Users/me/proj", true));
        assertEquals("/Volumes/Data/p", DockerHosts.mountSource("/Volumes/Data/p", true));
        assertEquals("/tmpx/a", DockerHosts.mountSource("/tmpx/a", true), "only whole path segments");
        assertEquals("/tmp/x", DockerHosts.mountSource("/tmp/x", false), "Linux keeps /tmp");
    }

    @Test
    void theMountArgumentsOfAWindowsProjectUseTheConvertedSource() throws Exception {
        Path project = Files.createDirectories(tmp.resolve("p"));
        Files.createDirectories(project.resolve(".jllm/scratchpad"));
        List<String> a = ProjectMounts.args(project, "/workspace", d -> "C:/Data/" + project.relativize(d).toString().replace('\\', '/'));
        assertTrue(a.contains("type=bind,src=C:/Data/.jllm,dst=/workspace/.jllm,readonly"), a.toString());
        assertTrue(a.contains("type=bind,src=C:/Data/.jllm/scratchpad,dst=/workspace/.jllm/scratchpad"), a.toString());
    }
}
