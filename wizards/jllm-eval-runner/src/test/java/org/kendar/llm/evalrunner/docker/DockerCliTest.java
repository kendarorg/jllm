package org.kendar.llm.evalrunner.docker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link DockerCli} and {@link Container} against {@link FakeDocker} (a separate process, as the real docker): no daemon needed. */
class DockerCliTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path state;
    private DockerCli docker;

    @BeforeEach
    void setUp() throws IOException {
        Files.writeString(state.resolve("info.json"),
                "{\"Architecture\":\"x86_64\",\"NCPU\":16,\"MemTotal\":34359738368,\"DockerRootDir\":\"/var/lib/docker\"}");
        docker = FakeDocker.cli(state);
    }

    private List<JsonNode> calls() throws IOException {
        List<JsonNode> out = new ArrayList<>();
        for (String line : Files.readAllLines(state.resolve("log.jsonl"))) {
            out.add(JSON.readTree(line));
        }
        return out;
    }

    private static List<String> args(JsonNode call) {
        List<String> out = new ArrayList<>();
        call.path("args").forEach(a -> out.add(a.asText()));
        return out;
    }

    @Test
    void infoArchitectureWorkersAndDisk() throws IOException {
        DockerCli.DaemonInfo info = docker.connect();
        assertEquals(new DockerCli.DaemonInfo("x86_64", 16, 34359738368L, "/var/lib/docker"), info);
        assertEquals(8, DockerCli.proposeWorkers(16, 34359738368L));
        assertEquals(1, DockerCli.proposeWorkers(1, 1L << 30));
        assertNull(docker.freeDiskGb(info.root()));
        Files.writeString(state.resolve("free-kb"), "20971520");
        assertEquals(20.0, docker.freeDiskGb(info.root()));
        assertEquals("tcp://fake:2375", calls().get(0).path("docker_host").asText());
        assertEquals(List.of("run", "--rm", "--network", "none", "-v", "/var/lib/docker:/r:ro", "alpine", "df", "-Pk", "/r"),
                args(calls().get(calls().size() - 1)));

        Files.writeString(state.resolve("info.json"), "{\"Architecture\":\"aarch64\"}");
        ContainerError arm = assertThrows(ContainerError.class, docker::connect);
        assertTrue(arm.getMessage().contains("aarch64"));
    }

    @Test
    void networksMustExistAndBeInternal() throws IOException {
        ContainerError missing = assertThrows(ContainerError.class, () -> docker.checkNetworkExists("nope"));
        assertTrue(missing.getMessage().contains("'nope' not found"), missing.getMessage());
        Files.createDirectories(state.resolve("networks"));
        Files.writeString(state.resolve("networks/open.json"), "{\"Name\":\"open\",\"Internal\":false}");
        Files.writeString(state.resolve("networks/closed.json"), "{\"Name\":\"closed\",\"Internal\":true}");
        docker.checkNetworkExists("open");
        ContainerError open = assertThrows(ContainerError.class, () -> docker.checkInternalNetwork("open"));
        assertTrue(open.getMessage().contains("not internal"));
        docker.checkInternalNetwork("closed");
    }

    @Test
    void imagesArePulledOnceAndPruneIsBestEffort() throws IOException {
        assertFalse(docker.imageExists("swebench/x:latest"));
        Files.writeString(state.resolve("pull-error"), "toomanyrequests: rate limit");
        ContainerError e = assertThrows(ContainerError.class, () -> docker.pull("swebench/x:latest"));
        assertTrue(e.getMessage().contains("toomanyrequests"), e.getMessage());
        Files.delete(state.resolve("pull-error"));
        docker.pull("swebench/x:latest");
        assertTrue(docker.imageExists("swebench/x:latest"));
        docker.removeImage("swebench/x:latest");
        assertFalse(docker.imageExists("swebench/x:latest"));
        docker.removeImage("swebench/x:latest");
    }

    @Test
    void containerLifecyclePutReadAndExecThroughFiles() throws IOException {
        Container c = new Container(docker, new DockerCli.ContainerSpec("img:1", "jllm-swe-r-t1-a", "4g", 1.5, 4096, null,
                Map.of("jllm-swe", "1")));
        c.start();
        List<JsonNode> log = calls();
        assertEquals(List.of("rm", "-f", "-v", "jllm-swe-r-t1-a"), args(log.get(0)));
        assertEquals(List.of("run", "-d", "--name", "jllm-swe-r-t1-a", "--user", "root", "--memory", "4g", "--memory-swap", "4g",
                "--cpus", "1.5", "--pids-limit", "4096", "--network", "none", "--label", "jllm-swe=1", "img:1", "tail", "-f",
                "/dev/null"), args(log.get(1)));

        byte[] big = new byte[3 * 1024 * 1024 + 7];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) i;
        }
        Path host = state.resolve("host.bin");
        Files.write(host, big);
        c.put(new Tar().dir("jllm").dir("jllm/out").file("jllm/a.txt", "héllo\n".getBytes(StandardCharsets.UTF_8))
                .file("jllm/big.bin", host).file("jllm/run.sh", "x".getBytes(StandardCharsets.UTF_8), true));
        assertEquals("héllo\n", new String(c.read("/jllm/a.txt"), StandardCharsets.UTF_8));
        assertArrayEquals(big, c.read("/jllm/big.bin"));
        assertEquals("755", Files.readString(state.resolve("containers/jllm-swe-r-t1-a/fs/jllm/run.sh.mode")));
        assertNull(c.read("/jllm/missing"));

        // the script, quotes and all, reaches bash unchanged; the key only as a variable of the docker process
        Files.writeString(state.resolve("rules.json"), "[{\"match\":\"echo \\\"a b\\\" 'c'\",\"rc\":3,\"out\":\"o\\n\",\"err\":\"e\"},"
                + "{\"match\":\"sleep\",\"hang\":true}]");
        Exec r = c.sh("echo \"a b\" 'c' $X", Map.of("SECRET_KEY", "s3cr3t value"), Duration.ofSeconds(60), "/testbed", "root");
        assertEquals(new Exec(3, "o\n", "e"), r);
        JsonNode exec = calls().stream().filter(x -> "exec".equals(x.path("args").get(0).asText())).findFirst().orElseThrow();
        List<String> argv = args(exec);
        assertEquals(List.of("exec", "-d", "-u", "root", "-w", "/testbed", "-e", "SECRET_KEY", "jllm-swe-r-t1-a", "/bin/bash", "-c"),
                argv.subList(0, 11));
        assertTrue(argv.get(11).startsWith("( echo \"a b\" 'c' $X ) > /jllm/out/x1-"), argv.get(11));
        assertFalse(String.join(" ", argv).contains("s3cr3t"));
        assertEquals("s3cr3t value", exec.path("env").path("SECRET_KEY").asText());

        Exec hung = c.sh("sleep 100", Duration.ofMillis(300));
        assertNull(hung.rc());

        c.remove();
        assertFalse(docker.running("jllm-swe-r-t1-a"));
        ContainerError gone = assertThrows(ContainerError.class, () -> c.sh("true", Duration.ofSeconds(5)));
        assertTrue(gone.getMessage().contains("cannot exec"), gone.getMessage());
        c.remove(); // twice: nothing
    }

    @Test
    void tarRoundTripAndNames() throws IOException {
        byte[] tar = new Tar().dir("d").file("d/f", "x".getBytes(StandardCharsets.UTF_8)).bytes();
        assertEquals("x", new String(Tar.firstFile(new ByteArrayInputStream(tar)), StandardCharsets.UTF_8));
        assertEquals(0, Tar.firstFile(new ByteArrayInputStream(new Tar().dir("d").bytes())).length);
        assertEquals("jllm-swe-r-t1-a_b-c.d", Container.safeName("jllm-swe", "r", "t1", "a_b/c.d"));
        assertEquals(120, Container.safeName("x".repeat(200)).length());
        assertEquals("'a b' plain ''\"'\"'q'\"'\"''", Container.join(List.of("a b", "plain", "'q'")));
        assertEquals("''", Container.quote(""));
        assertEquals("2", DockerCli.decimal(2.0));
        assertEquals("0.5", DockerCli.decimal(0.5));
    }

    @Test
    void windowsQuotingRoundTrips() {
        assertEquals("plain", Processes.windowsQuote("plain"));
        assertEquals("\"a b\"", Processes.windowsQuote("a b"));
        assertEquals("\"a\\\"b\"", Processes.windowsQuote("a\"b"));
        assertEquals("\"a\\\\\\\"b\"", Processes.windowsQuote("a\\\"b"));
        assertEquals("\"\"", Processes.windowsQuote(""));
        assertEquals("C:\\x\\", Processes.windowsQuote("C:\\x\\"));
    }
}
