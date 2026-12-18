package org.kendar.llm.harness.sandbox;

import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.util.BoundedBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.security.cert.X509Certificate;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.StringJoiner;

/**
 * HTTP client of one sandbox container's exec daemon. Every request carries the container's token in
 * {@code X-Jllm-Token}; the daemon answers an empty 401 to anything else.
 */
public final class DaemonClient {

    /** Header carrying the per-container token. */
    public static final String TOKEN_HEADER = "X-Jllm-Token";
    /** Header naming the chat whose directory is the file root of the request (user-scope containers). */
    public static final String CHAT_HEADER = "X-Jllm-Chat";

    /** Largest answer of a control call (health, setup, exec start and poll): the daemon caps command output far below. */
    public static final long MAX_CONTROL_RESPONSE = 16L * 1024 * 1024;
    /** Largest answer of a file call (one file read through the sandbox). */
    public static final long MAX_FILE_RESPONSE = 256L * 1024 * 1024;

    public record Response(int status, byte[] body) {
        public String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(DaemonClient.class);
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private final HttpClient http;
    private final String base;
    private final String token;
    private final String chat;

    /**
     * @param hostSpec where the published port is reachable: 127.0.0.1, the address of a remote docker host, either
     *                 optionally prefixed {@code http://} or {@code https://} (default http)
     * @param docker   supplies {@code allowInsecure} and the optional truststore for https
     * @throws SandboxUnavailableException plain http to a non-loopback host while {@code allowInsecure} is false, or an
     *                                     unreadable truststore
     */
    public DaemonClient(HarnessConfig.Docker docker, String hostSpec, int port, String token) {
        this(docker, hostSpec, port, token, Tls.AS_SPECIFIED);
    }

    /** How the daemon is reached; see {@link #DaemonClient(HarnessConfig.Docker, String, int, String, Tls)}. */
    public static final class Tls {
        /** https only when the host spec says so (a reverse proxy in front of the daemon, or none: plain http). */
        public static final Tls AS_SPECIFIED = new Tls(false, null);
        /** The daemon serves operator-supplied files: https, the truststore and normal host name verification. */
        public static final Tls OPERATOR = new Tls(true, null);

        private final boolean https;
        private final X509Certificate pin;

        private Tls(boolean https, X509Certificate pin) {
            this.https = https;
            this.pin = pin;
        }

        /** The daemon serves its own certificate: https, trusting exactly {@code cert}, whatever the host name. */
        public static Tls pinned(X509Certificate cert) {
            return new Tls(true, java.util.Objects.requireNonNull(cert));
        }
    }

    /**
     * @param tls {@link Tls#pinned} trusts one generated certificate by fingerprint (no host name check, no
     *            truststore); {@link Tls#OPERATOR} uses the truststore and host name verification
     */
    public DaemonClient(HarnessConfig.Docker docker, String hostSpec, int port, String token, Tls tls) {
        this.base = tls.https ? baseUrl(forceHttps(hostSpec), port, docker.allowInsecure())
                : baseUrl(hostSpec, port, docker.allowInsecure());
        this.token = token;
        this.chat = null;
        HttpClient.Builder hb = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5));
        if (tls.pin != null) hb.sslContext(pinnedContext(tls.pin));
        else if (base.startsWith("https://")) hb.sslContext(sslContext(docker.trustStore(), docker.trustStorePassword()));
        this.http = hb.build();
    }

    private static String forceHttps(String hostSpec) {
        String h = hostSpec.strip();
        if (h.toLowerCase(Locale.ROOT).startsWith("http://")) h = h.substring(7);
        return h.toLowerCase(Locale.ROOT).startsWith("https://") ? h : "https://" + h;
    }

    private static SSLContext pinnedContext(X509Certificate cert) {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new PinnedTrustManager(cert)}, null);
            return ctx;
        } catch (GeneralSecurityException e) {
            throw new SandboxUnavailableException("Cannot set up TLS to the sandbox daemon: " + e.getMessage());
        }
    }

    private DaemonClient(DaemonClient from, String chat) {
        this.http = from.http;
        this.base = from.base;
        this.token = from.token;
        this.chat = chat;
    }

    /** The same daemon, with the file roots of {@code chatId}: {@code /workspace/<chatId>} and its scratchpad. */
    public DaemonClient forChat(String chatId) {
        return new DaemonClient(this, chatId);
    }

    /** Builds {@code scheme://host:port}; refuses (or warns about) cleartext http to a non-loopback host. */
    static String baseUrl(String hostSpec, int port, boolean allowInsecure) {
        String h = hostSpec.strip();
        String scheme = "http";
        String lower = h.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://")) {
            scheme = "https";
            h = h.substring(8);
        } else if (lower.startsWith("http://")) {
            h = h.substring(7);
        }
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (scheme.equals("http") && !isLoopback(h)) {
            if (!allowInsecure) {
                throw new SandboxUnavailableException("Refusing plain http to the remote sandbox daemon at " + h
                        + ": the token and commands would cross the network in cleartext. Use an https:// "
                        + "sandbox.docker.remoteHost (TLS in front of the daemon port), an SSH tunnel to 127.0.0.1, "
                        + "or set sandbox.docker.allowInsecure=true on a trusted network.");
            }
            if (WARNED.add(h)) {
                log.warn("Sandbox daemon at {} is reached over plain http: the token and the commands travel in "
                        + "cleartext. Use https, an SSH tunnel, or a trusted network only.", h);
            }
        }
        return scheme + "://" + (h.contains(":") ? "[" + h + "]" : h) + ":" + port;
    }

    static boolean isLoopback(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.startsWith("127.") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1");
    }

    private static SSLContext sslContext(String trustStore, String password) {
        try {
            if (trustStore == null || trustStore.isBlank()) return SSLContext.getDefault();
            KeyStore ks = KeyStore.getInstance(trustStore.toLowerCase(Locale.ROOT).endsWith(".jks") ? "JKS" : "PKCS12");
            try (InputStream in = Files.newInputStream(Path.of(trustStore.strip()))) {
                ks.load(in, password == null ? new char[0] : password.toCharArray());
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (IOException | GeneralSecurityException e) {
            throw new SandboxUnavailableException("Cannot load sandbox.docker.trustStore " + trustStore + ": "
                    + e.getMessage());
        }
    }

    /**
     * One request; {@code query} values are URL-encoded.
     *
     * @param maxResponse most bytes of the answer read; a larger one is abandoned
     * @throws BoundedBody.TooLargeException when the answer exceeds {@code maxResponse}
     */
    public Response call(String method, String path, Map<String, String> query, byte[] body, String contentType,
                         Duration timeout, long maxResponse) throws IOException, InterruptedException {
        return send(method, path, query, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body), contentType, timeout, maxResponse);
    }

    /**
     * A POST whose body is streamed from {@code body} (opened once per attempt) with a known {@code length}: nothing is
     * held in memory, and the request carries a Content-Length (the daemon does not take chunked bodies).
     */
    public Response post(String path, java.util.function.Supplier<InputStream> body, long length, String contentType,
                         Duration timeout, long maxResponse) throws IOException, InterruptedException {
        return send("POST", path, null, HttpRequest.BodyPublishers.fromPublisher(
                HttpRequest.BodyPublishers.ofInputStream(body), length), contentType, timeout, maxResponse);
    }

    /**
     * A GET whose answer is written to {@code target}, never held in memory.
     *
     * @return the status; the body (an error text when it is not 200) is in {@code target}
     * @throws BoundedBody.TooLargeException when the answer exceeds {@code maxResponse}
     */
    public int download(String path, Duration timeout, long maxResponse, Path target)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
                .header(TOKEN_HEADER, token);
        if (chat != null) b.header(CHAT_HEADER, chat);
        try {
            return http.send(b.GET().build(), BoundedBody.ofFile(maxResponse, target)).statusCode();
        } catch (IOException e) {
            BoundedBody.TooLargeException tooLarge = BoundedBody.tooLarge(e);
            if (tooLarge != null) throw tooLarge; // HttpClient wraps the handler's failure
            throw e;
        }
    }

    private Response send(String method, String path, Map<String, String> query, HttpRequest.BodyPublisher pub,
                          String contentType, Duration timeout, long maxResponse) throws IOException, InterruptedException {
        StringBuilder url = new StringBuilder(base).append(path);
        if (query != null && !query.isEmpty()) {
            StringJoiner sj = new StringJoiner("&", "?", "");
            query.forEach((k, v) -> {
                if (v != null) sj.add(k + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8));
            });
            url.append(sj);
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url.toString())).timeout(timeout)
                .header(TOKEN_HEADER, token);
        if (chat != null) b.header(CHAT_HEADER, chat);
        if (contentType != null) b.header("Content-Type", contentType);
        try {
            HttpResponse<byte[]> r = http.send(b.method(method, pub).build(), BoundedBody.ofBytes(maxResponse));
            return new Response(r.statusCode(), r.body());
        } catch (IOException e) {
            BoundedBody.TooLargeException tooLarge = BoundedBody.tooLarge(e);
            if (tooLarge != null) throw tooLarge; // HttpClient wraps the handler's failure
            throw e;
        }
    }
}
