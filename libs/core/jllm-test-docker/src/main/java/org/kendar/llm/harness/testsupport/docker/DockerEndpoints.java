package org.kendar.llm.harness.testsupport.docker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Where every test that needs docker looks for the daemon, in one place. Order:
 * <ol>
 *   <li>{@code DOCKER_HOST}, when set;</li>
 *   <li>{@value #LOCALHOST_TCP} (for instance dockerd in WSL listening on localhost);</li>
 *   <li>the local socket: on Linux the unix socket {@value #UNIX_SOCKET}, on Windows the named pipe {@value #WINDOWS_PIPE}
 *   (Docker Desktop).</li>
 * </ol>
 * A candidate is used only when the daemon behind it answers within a short time and runs Linux containers (a Docker
 * in Windows-containers mode, as on Windows CI runners, cannot start the Linux images of the tests); otherwise the next
 * one is tried. {@link #resolve()} gives the first that answers (computed once per JVM); tests skip when it is empty
 * ({@link RequiresDocker}) and hand the endpoint to the code under test ({@link Endpoint#uri()},
 * {@link Endpoint#applyTo(ProcessBuilder)}, {@link Endpoint#cliArgs()}). Testcontainers gets the same endpoint through
 * {@link ResolvedDockerStrategy}. Nothing here starts docker.
 */
public final class DockerEndpoints {

    public static final String LOCALHOST_TCP = "tcp://localhost:2375";
    public static final String UNIX_SOCKET = "unix:///var/run/docker.sock";
    public static final String WINDOWS_PIPE = "npipe:////./pipe/docker_engine";

    /** The platforms that have a local socket candidate. */
    enum Os { LINUX, WINDOWS, OTHER }
    /** Connect and read limit of one probe; the whole probe of one candidate is cut at {@code 2 *} this. */
    static final int PROBE_TIMEOUT_MS = 1500;

    /** One place to try. {@code source} says where it came from: {@code DOCKER_HOST}, {@code localhost}, {@code socket}. */
    public record Endpoint(String uri, String source) {

        /** Makes the docker CLI started by {@code pb} talk to this endpoint. */
        public ProcessBuilder applyTo(ProcessBuilder pb) {
            pb.environment().put("DOCKER_HOST", uri);
            return pb;
        }

        /** The words to put right after {@code docker} on a command line to select this endpoint. */
        public List<String> cliArgs() {
            return List.of("-H", uri);
        }

        /** The host to reach published ports on: the host of a tcp endpoint, else loopback. */
        public String publishedHost() {
            try {
                String h = URI.create(uri).getHost();
                return h == null || h.isBlank() ? "127.0.0.1" : h;
            } catch (IllegalArgumentException e) {
                return "127.0.0.1";
            }
        }
    }

    private static volatile Optional<Endpoint> resolved;

    private DockerEndpoints() {
    }

    /** The endpoint tests use, or empty when no daemon answers. Computed once. */
    public static Optional<Endpoint> resolve() {
        Optional<Endpoint> r = resolved;
        if (r == null) {
            synchronized (DockerEndpoints.class) {
                r = resolved;
                if (r == null) {
                    r = resolve(System::getenv, os(), DockerEndpoints::answers);
                    resolved = r;
                }
            }
        }
        return r;
    }

    /** The endpoint, or fail with a message: for code that cannot go on without one. */
    public static Endpoint require() {
        return resolve().orElseThrow(() -> new IllegalStateException("No docker daemon answers: " + describe()));
    }

    /** As {@link #resolve()} with the environment, the platform and the probe given (for tests); nothing is cached. */
    static Optional<Endpoint> resolve(Function<String, String> env, Os os, Predicate<String> probe) {
        return candidates(env, os).stream().filter(e -> probe.test(e.uri())).findFirst();
    }

    /** What was tried, for skip messages. */
    public static String describe() {
        StringBuilder sb = new StringBuilder("tried");
        for (Endpoint e : candidates(System::getenv, os())) sb.append(' ').append(e.source()).append('=').append(e.uri());
        return sb.toString();
    }

    /** The places to try on this machine, in order, whether or not anything answers there. */
    public static List<Endpoint> candidates() {
        return candidates(System::getenv, os());
    }

    /** As {@link #candidates()}, with the environment and the platform given (for tests). */
    static List<Endpoint> candidates(Function<String, String> env, Os os) {
        List<Endpoint> all = new ArrayList<>();
        String host = env.apply("DOCKER_HOST");
        if (host != null && !host.isBlank()) all.add(new Endpoint(host.strip(), "DOCKER_HOST"));
        all.add(new Endpoint(LOCALHOST_TCP, "localhost"));
        if (os == Os.LINUX) all.add(new Endpoint(UNIX_SOCKET, "socket"));
        if (os == Os.WINDOWS) all.add(new Endpoint(WINDOWS_PIPE, "socket"));
        return List.copyOf(all);
    }

    /**
     * True when a docker daemon running Linux containers answers at {@code uri} within a short time. {@code tcp://} and
     * {@code unix://} get an HTTP {@code /version}; other schemes ({@code ssh://}, {@code npipe://}) are asked through
     * {@code docker -H uri version}. Never throws and never takes more than a few seconds.
     */
    public static boolean answers(String uri) {
        URI u;
        try {
            u = URI.create(uri.strip());
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.isEmpty()) return false;
        boolean cli = !List.of("tcp", "http", "https", "unix").contains(scheme);
        ExecutorService ex = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "docker-probe");
            t.setDaemon(true);
            return t;
        });
        Future<Boolean> f = ex.submit(() -> cli ? cliAnswers(uri.strip()) : switch (scheme) {
            case "unix" -> unixAnswers(u.getPath());
            default -> tcpAnswers(u);
        });
        try {
            return f.get(cli ? 4L * PROBE_TIMEOUT_MS : 2L * PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) { // timeout or failure: an unreachable daemon is an answer, not an error
            f.cancel(true);
            return false;
        } finally {
            ex.shutdownNow();
        }
    }

    private static final byte[] PING = "GET /version HTTP/1.0\r\nHost: docker\r\nConnection: close\r\n\r\n"
            .getBytes(StandardCharsets.US_ASCII);
    /** The most of a {@code /version} response read (a real one is about 1 KiB). */
    private static final int MAX_RESPONSE = 16 * 1024;
    private static final java.util.regex.Pattern LINUX_OS = java.util.regex.Pattern.compile("\"Os\"\\s*:\\s*\"linux\"");

    /**
     * 200 with {@code "Os":"linux"} in the {@code /version} body is a Linux daemon; 400 is a TLS daemon refusing plain
     * http, still a daemon (its platform cannot be read, so it is taken as one).
     */
    static boolean pong(String response) {
        if (response.startsWith("HTTP/1.0 400") || response.startsWith("HTTP/1.1 400")) return true;
        return (response.startsWith("HTTP/1.0 200") || response.startsWith("HTTP/1.1 200")) && LINUX_OS.matcher(response).find();
    }

    private static boolean tcpAnswers(URI u) {
        if (u.getHost() == null) return false;
        int port = u.getPort() > 0 ? u.getPort() : 2375;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(u.getHost(), port), PROBE_TIMEOUT_MS);
            s.setSoTimeout(PROBE_TIMEOUT_MS);
            OutputStream out = s.getOutputStream();
            out.write(PING);
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream resp = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while (resp.size() < MAX_RESPONSE && (n = in.read(buf)) >= 0) resp.write(buf, 0, n);
            return pong(resp.toString(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) { // boundary: unreachable is an answer, not an error
            return false;
        }
    }

    private static boolean unixAnswers(String path) {
        if (path == null || path.isBlank() || !Files.exists(Path.of(path))) return false;
        try (SocketChannel c = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            c.connect(UnixDomainSocketAddress.of(path));
            ByteBuffer req = ByteBuffer.wrap(PING);
            while (req.hasRemaining()) c.write(req);
            ByteBuffer resp = ByteBuffer.allocate(MAX_RESPONSE);
            while (resp.hasRemaining() && c.read(resp) >= 0) {
                // read the whole response (the daemon closes after it)
            }
            return pong(new String(resp.array(), 0, resp.position(), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) { // boundary: no permission or nobody listening
            return false;
        }
    }

    private static boolean cliAnswers(String uri) {
        Process p;
        try {
            p = new ProcessBuilder("docker", "-H", uri, "version", "--format", "{{.Server.Os}}")
                    .redirectErrorStream(true).start();
        } catch (IOException e) { // no docker binary
            return false;
        }
        try {
            p.getOutputStream().close();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread drain = new Thread(() -> {
                try {
                    p.getInputStream().transferTo(out);
                } catch (IOException ignored) {
                    // the process is gone
                }
            }, "docker-probe-drain");
            drain.setDaemon(true);
            drain.start();
            if (!p.waitFor(3L * PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return false;
            }
            drain.join(PROBE_TIMEOUT_MS);
            return p.exitValue() == 0 && "linux".equals(out.toString(StandardCharsets.UTF_8).strip());
        } catch (IOException e) { // stdin of the probe would not close
            p.destroyForcibly();
            return false;
        } catch (InterruptedException e) { // the probe timed out and was cancelled: do not leave docker running
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Os os() {
        String n = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return n.contains("linux") ? Os.LINUX : n.contains("windows") ? Os.WINDOWS : Os.OTHER;
    }
}
