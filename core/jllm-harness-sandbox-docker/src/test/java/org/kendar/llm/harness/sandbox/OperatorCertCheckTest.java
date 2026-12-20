package org.kendar.llm.harness.sandbox;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.HarnessConfig;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The expiry warning and the reload of an operator certificate, against a fake daemon (plain http on loopback). */
class OperatorCertCheckTest {

    private HttpServer server;
    private final AtomicReference<Instant> expiry = new AtomicReference<>();
    private final AtomicReference<Instant> afterReload = new AtomicReference<>();
    private final List<String> reloads = new ArrayList<>();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private ContainerRegistry.Container container() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/health", ex -> reply(ex, "{\"ok\":true,\"certNotAfter\":\"" + expiry.get() + "\"}"));
        server.createContext("/rotate-cert", ex -> {
            reloads.add(ex.getRequestMethod());
            if (afterReload.get() != null) expiry.set(afterReload.get());
            reply(ex, "{\"ok\":true}");
        });
        server.start();
        DaemonClient client = new DaemonClient(HarnessConfig.Docker.defaults(), "127.0.0.1",
                server.getAddress().getPort(), "tok");
        return new ContainerRegistry.Container("c", client, null, null, null, java.time.Clock.systemUTC());
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    private static ContainerRegistry registry(List<String> warnings) {
        return new ContainerRegistry(null, null, null, null, null, null, warnings::add);
    }

    @Test
    void warnsOncePerContainerWhenExpiryIsNear() throws Exception {
        expiry.set(Instant.now().plus(Duration.ofDays(10)));
        ContainerRegistry.Container c = container();
        List<String> warnings = new ArrayList<>();
        ContainerRegistry r = registry(warnings);
        r.checkOperatorCert(c);
        r.checkOperatorCert(c);
        assertEquals(1, warnings.size());
        assertEquals(0, reloads.size()); // more than a day left: no reload
    }

    @Test
    void farExpiryDoesNotWarn() throws Exception {
        expiry.set(Instant.now().plus(Duration.ofDays(60)));
        List<String> warnings = new ArrayList<>();
        registry(warnings).checkOperatorCert(container());
        assertEquals(0, warnings.size());
    }

    @Test
    void replacedCertificateIsPickedUpAfterTheReload() throws Exception {
        expiry.set(Instant.now().plus(Duration.ofHours(3)));
        afterReload.set(Instant.now().plus(Duration.ofDays(90)));
        List<String> warnings = new ArrayList<>();
        registry(warnings).checkOperatorCert(container());
        assertEquals(List.of("POST"), reloads);
        assertEquals(0, warnings.size()); // the new certificate is good: nothing to warn about
    }

    @Test
    void unchangedFilesStillWarnAfterTheReload() throws Exception {
        expiry.set(Instant.now().plus(Duration.ofHours(3)));
        List<String> warnings = new ArrayList<>();
        registry(warnings).checkOperatorCert(container());
        assertEquals(List.of("POST"), reloads);
        assertEquals(1, warnings.size());
    }
}
