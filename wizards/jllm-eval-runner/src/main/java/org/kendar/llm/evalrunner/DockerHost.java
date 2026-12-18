package org.kendar.llm.evalrunner;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Which docker daemon the benches use. Order, the first one that accepts a connection wins:
 * <ol>
 *     <li>{@code DOCKER_HOST}, when set;</li>
 *     <li>the local docker: on Windows the Docker Desktop named pipes, then {@code tcp://localhost:2375} (for instance
 *     dockerd in WSL listening on localhost);</li>
 *     <li>on Linux and macOS the socket files: {@code /var/run/docker.sock}, then the per-user ones of Docker Desktop
 *     ({@code ~/.docker/run/docker.sock}, {@code ~/.docker/desktop/docker.sock}).</li>
 * </ol>
 * The chosen endpoint is handed to every step as {@code DOCKER_HOST}, so the Python runners and the docker CLI talk to
 * the same daemon (the Python side uses the docker SDK default, {@code docker.from_env()}).
 */
public final class DockerHost {

    public static final String LOCALHOST_TCP = "tcp://localhost:2375";
    public static final String UNIX_SOCKET = "unix:///var/run/docker.sock";
    public static final List<String> NPIPES = List.of("npipe:////./pipe/docker_engine", "npipe:////./pipe/dockerDesktopLinuxEngine");
    public static final List<String> USER_SOCKETS = List.of(".docker/run/docker.sock", ".docker/desktop/docker.sock");
    private static final int CONNECT_TIMEOUT_MS = 500;

    /**
     * @param host    the endpoint to use
     * @param skipped the candidates tried before it, not reachable
     */
    public record Selection(String host, List<String> skipped) {
        /** A warning line when earlier candidates were skipped, else null. */
        public String warning() {
            return skipped.isEmpty() ? null
                    : "WARNING: docker daemon not used: " + String.join("; ", skipped) + "; using " + host;
        }
    }

    /** No candidate answers. */
    public static final class NotReachable extends RuntimeException {
        public NotReachable(String message) {
            super(message);
        }
    }

    private DockerHost() {
    }

    static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /** The endpoints to try, in order, without duplicates. */
    public static List<String> candidates(Map<String, String> env, boolean windows, String home) {
        List<String> out = new ArrayList<>();
        String host = env.getOrDefault("DOCKER_HOST", "").strip();
        if (!host.isEmpty()) {
            out.add(host);
        }
        List<String> local = new ArrayList<>();
        if (windows) {
            local.addAll(NPIPES);
        }
        local.add(LOCALHOST_TCP);
        if (!windows) {
            local.add(UNIX_SOCKET);
            for (String s : USER_SOCKETS) {
                local.add("unix://" + Path.of(home).resolve(s).toString().replace('\\', '/'));
            }
        }
        for (String c : local) {
            if (!out.contains(c)) {
                out.add(c);
            }
        }
        return out;
    }

    /** The first reachable candidate of this machine. */
    public static Selection select(Map<String, String> env) {
        return select(candidates(env, windows(), System.getProperty("user.home", "")), DockerHost::reachable);
    }

    static Selection select(List<String> candidates, Predicate<String> reachable) {
        List<String> skipped = new ArrayList<>();
        for (String uri : candidates) {
            if (reachable.test(uri)) {
                return new Selection(uri, List.copyOf(skipped));
            }
            skipped.add(uri + " is not reachable");
        }
        throw new NotReachable("no docker daemon reachable: " + String.join("; ", skipped)
                + ". Set DOCKER_HOST, or start Docker (local or on " + LOCALHOST_TCP + ").");
    }

    /**
     * True when something accepts a connection at {@code uri}: {@code tcp}/{@code http(s)}, {@code npipe} (Windows) and
     * {@code unix} are probed; other schemes ({@code ssh}) cannot be probed here and count as reachable: the docker
     * client decides.
     */
    public static boolean reachable(String uri) {
        URI u;
        try {
            u = URI.create(uri.strip());
        } catch (IllegalArgumentException e) {
            return false;
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        switch (scheme) {
            case "tcp", "http", "https" -> {
                if (u.getHost() == null) {
                    return false;
                }
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(u.getHost(), u.getPort() < 0 ? 2375 : u.getPort()), CONNECT_TIMEOUT_MS);
                    return true;
                } catch (IOException | IllegalArgumentException e) {
                    return false;
                }
            }
            case "npipe" -> {
                // npipe:////./pipe/name is the Windows pipe \\.\pipe\name; existence is checked without connecting
                return windows() && u.getPath() != null && new File(u.getPath().replace('/', '\\')).exists();
            }
            case "unix" -> {
                if (u.getPath() == null || u.getPath().isEmpty() || !Files.exists(Path.of(u.getPath()))) {
                    return false;
                }
                try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                    ch.connect(UnixDomainSocketAddress.of(u.getPath()));
                    return true;
                } catch (IOException | UnsupportedOperationException e) {
                    return false;
                }
            }
            case "" -> {
                return false;
            }
            default -> {
                return true;
            }
        }
    }
}
