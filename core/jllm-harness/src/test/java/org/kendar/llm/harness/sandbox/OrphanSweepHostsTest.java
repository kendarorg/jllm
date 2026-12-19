package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The orphan sweep visits the main docker host and every host of the allowlist, skipping unreachable ones. */
class OrphanSweepHostsTest {

    private static final String GONE = "jllm=1,jllm.kind=web,jllm.owner=gone,jllm.scope=chat";
    private static final String LIVE = "jllm=1,jllm.kind=web,jllm.owner=live,jllm.scope=chat";

    @TempDir
    Path tmp;

    /** A docker CLI per host ({@code -H host} picks it, none is the main one); no real docker. */
    static final class HostsDocker implements DockerCommandRunner {
        final Map<String, String> listings = new ConcurrentHashMap<>();
        volatile java.util.Set<String> unreachable = java.util.Set.of();
        final List<String> removed = new CopyOnWriteArrayList<>();
        final List<String> volumes = new CopyOnWriteArrayList<>();
        final List<String> stopped = new CopyOnWriteArrayList<>();

        @Override
        public Result run(List<String> argv, Duration timeout) {
            String host = argv.get(1).equals("-H") ? argv.get(2) : "";
            List<String> rest = argv.subList(host.isEmpty() ? 1 : 3, argv.size());
            if (unreachable.contains(host)) return new Result("", "Cannot connect to " + host, 1, false);
            return switch (rest.get(0)) {
                case "version" -> new Result("25.0", "", 0, false);
                case "ps" -> new Result(listings.getOrDefault(host, ""), "", 0, false);
                case "rm" -> {
                    removed.add(host + "|" + rest.get(rest.size() - 1));
                    yield new Result("", "", 0, false);
                }
                case "stop" -> {
                    stopped.add(host + "|" + rest.get(rest.size() - 1));
                    yield new Result("", "", 0, false);
                }
                case "volume" -> {
                    volumes.add(host + "|" + rest.get(rest.size() - 1));
                    yield new Result("", "", 0, false);
                }
                default -> new Result("", "", 0, false);
            };
        }

        @Override
        public Process start(List<String> argv) {
            throw new UnsupportedOperationException();
        }
    }

    private RemoteExecSandboxExecutor web(HostsDocker docker, RemoteExecSandboxExecutor.Kind kind) {
        return new RemoteExecSandboxExecutor(HarnessConfig.defaults(), docker, null, new ChatDirLayout(tmp),
                kind, tmp, null, null, null, null);
    }

    private static DockerHostSpec spec(String name, String host) {
        return new DockerHostSpec(name, host, "/trust/" + name + ".p12", "pw", false);
    }

    @Test
    void sweepsMainAndEveryAllowlistedHost() {
        var docker = new HostsDocker();
        docker.listings.put("", "jllm-web-gone " + GONE + "\njllm-web-live " + LIVE + "\n");
        docker.listings.put("tcp://a:2376", "jllm-web-gone-a " + GONE + "\n");
        docker.listings.put("ssh://u@b", "jllm-web-gone-b " + GONE + "\n");
        var removed = web(docker, RemoteExecSandboxExecutor.Kind.WEB).sweepOrphans("live"::equals,
                List.of(spec("a", "tcp://a:2376"), spec("b", "ssh://u@b")));
        assertEquals(List.of("jllm-web-gone", "jllm-web-gone-a", "jllm-web-gone-b"), removed);
        assertTrue(docker.removed.contains("|jllm-web-gone"));
        assertTrue(docker.removed.contains("tcp://a:2376|jllm-web-gone-a"), "removed on the host it lives on");
        assertTrue(docker.removed.contains("ssh://u@b|jllm-web-gone-b"));
        assertEquals(3, docker.removed.stream().filter(r -> r.contains("gone")).count(), "the live one stays");
    }

    @Test
    void anUnreachableHostIsSkippedAndTheOthersGoOn() {
        var docker = new HostsDocker();
        docker.unreachable = java.util.Set.of("tcp://down:2376");
        docker.listings.put("", "jllm-web-gone " + GONE + "\n");
        docker.listings.put("tcp://down:2376", "jllm-web-x " + GONE + "\n");
        docker.listings.put("tcp://up:2376", "jllm-web-y " + GONE + "\n");
        var removed = web(docker, RemoteExecSandboxExecutor.Kind.WEB).sweepOrphans(c -> false,
                List.of(spec("down", "tcp://down:2376"), spec("up", "tcp://up:2376")));
        assertEquals(List.of("jllm-web-gone", "jllm-web-y"), removed);
    }

    @Test
    void aHostListedTwiceIsSweptOnce() {
        var docker = new HostsDocker();
        docker.listings.put("tcp://a:2376", "jllm-web-gone-a " + GONE + "\n");
        var removed = web(docker, RemoteExecSandboxExecutor.Kind.WEB).sweepOrphans(c -> false,
                List.of(spec("a", "tcp://a:2376"), spec("a2", "tcp://a:2376")));
        assertEquals(List.of("jllm-web-gone-a"), removed);
        assertEquals(1, docker.removed.size());
    }

    @Test
    void theCliSweepsNothing() {
        var docker = new HostsDocker();
        docker.listings.put("tcp://a:2376", "jllm-web-gone-a " + GONE + "\n");
        assertTrue(web(docker, RemoteExecSandboxExecutor.Kind.CLI)
                .sweepOrphans(c -> false, List.of(spec("a", "tcp://a:2376"))).isEmpty());
    }

    @Test
    void droppingAUserRemovesTheirContainersAndVolumeOnEveryAllowlistedHost() {
        var docker = new HostsDocker();
        docker.listings.put("", "jllm-web-main\n");
        docker.listings.put("tcp://a:2376", "jllm-web-a\n");
        docker.listings.put("ssh://u@b", "jllm-web-b\n");
        docker.unreachable = java.util.Set.of("ssh://u@b");
        var removed = web(docker, RemoteExecSandboxExecutor.Kind.WEB).dropUser("alice", List.of(),
                List.of(spec("a", "tcp://a:2376"), spec("b", "ssh://u@b")));
        assertTrue(removed.contains("jllm-web-main") && removed.contains("jllm-web-a"), removed.toString());
        assertTrue(removed.stream().anyMatch(r -> r.contains("ssh://u@b") && r.contains("skipped")), "the dead host is reported");
        assertTrue(docker.removed.contains("tcp://a:2376|jllm-web-a"), "removed on the host it lives on");
        assertTrue(docker.volumes.contains("|jllm-alice") && docker.volumes.contains("tcp://a:2376|jllm-alice"),
                docker.volumes.toString());
    }

    @Test
    void stoppingAUserStopsTheirContainersOnEveryHostAndKeepsEverythingElse() {
        var docker = new HostsDocker();
        docker.listings.put("", "jllm-web-main\n");
        docker.listings.put("tcp://a:2376", "jllm-web-a\n");
        docker.listings.put("ssh://u@b", "jllm-web-b\n");
        docker.unreachable = java.util.Set.of("ssh://u@b");
        var box = web(docker, RemoteExecSandboxExecutor.Kind.WEB);
        List<String> events = new CopyOnWriteArrayList<>();
        box.onEvent(e -> events.add(e.action() + " " + e.detail()));
        var stopped = box.stopUser("alice", List.of(spec("a", "tcp://a:2376"), spec("b", "ssh://u@b")));
        assertTrue(stopped.contains("jllm-web-main") && stopped.contains("jllm-web-a"), stopped.toString());
        assertTrue(stopped.stream().anyMatch(r -> r.contains("ssh://u@b") && r.contains("skipped")), "the dead host is reported");
        assertTrue(docker.stopped.contains("|jllm-web-main"), docker.stopped.toString());
        assertTrue(docker.stopped.contains("tcp://a:2376|jllm-web-a"), "stopped on the host it lives on");
        assertTrue(docker.removed.isEmpty() && docker.volumes.isEmpty(), "nothing is removed: the data stays");
        assertTrue(events.stream().anyMatch(e -> e.startsWith("stop user disabled")), events.toString());
    }
}
