package org.kendar.llm.harness.sandbox;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The certificate pin of the daemon client, against an in-process {@link HttpsServer} (no Docker, no Python). */
class DaemonClientPinTest {

    @TempDir
    Path tmp;
    private final List<HttpsServer> servers = new ArrayList<>();

    @AfterEach
    void stop() {
        servers.forEach(s -> s.stop(0));
    }

    /** A self-signed EC P-256 certificate, CN=jllm-sandbox, no SAN, made with the JDK's own keytool. */
    private KeyStore newStore(String name) throws Exception {
        return newStore(name, "30", null);
    }

    private KeyStore newStore(String name, String validityDays, String startDate) throws Exception {
        Path file = tmp.resolve(name + ".p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "keytool.exe" : "keytool").toString();
        List<String> cmd = new ArrayList<>(List.of(keytool, "-genkeypair", "-alias", "jllm", "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=jllm-sandbox", "-validity", validityDays, "-storetype",
                "PKCS12", "-keystore", file.toString(), "-storepass", "changeit"));
        if (startDate != null) cmd.addAll(List.of("-startdate", startDate));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertEquals(0, p.waitFor());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            ks.load(in, "changeit".toCharArray());
        }
        return ks;
    }

    private int serve(KeyStore ks, String token) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        HttpsServer s = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        s.setHttpsConfigurator(new HttpsConfigurator(ctx));
        s.createContext("/health", ex -> {
            boolean ok = token.equals(ex.getRequestHeaders().getFirst(DaemonClient.TOKEN_HEADER));
            ex.sendResponseHeaders(ok ? 200 : 401, -1);
            ex.close();
        });
        s.start();
        servers.add(s);
        return s.getAddress().getPort();
    }

    private static int health(DaemonClient c) throws IOException, InterruptedException {
        return c.call("GET", "/health", null, null, null, Duration.ofSeconds(10), DaemonClient.MAX_CONTROL_RESPONSE)
                .status();
    }

    private static HarnessConfig.Docker docker() {
        return HarnessConfig.Docker.defaults();
    }

    @Test
    void thePinnedCertificateIsAcceptedWhateverTheHostName() throws Exception {
        KeyStore ks = newStore("a");
        int port = serve(ks, "tok");
        X509Certificate cert = (X509Certificate) ks.getCertificate("jllm");
        // 127.0.0.1 is not in the certificate (CN=jllm-sandbox, no SAN): a host name check would refuse it
        DaemonClient c = new DaemonClient(docker(), "127.0.0.1", port, "tok", DaemonClient.Tls.pinned(cert));
        assertEquals(200, health(c));
        DaemonClient wrong = new DaemonClient(docker(), "localhost", port, "bad", DaemonClient.Tls.pinned(cert));
        assertEquals(401, health(wrong), "the token still decides");
    }

    @Test
    void anotherCertificateIsRefused() throws Exception {
        int port = serve(newStore("served"), "tok");
        X509Certificate pinned = (X509Certificate) newStore("other").getCertificate("jllm");
        DaemonClient c = new DaemonClient(docker(), "127.0.0.1", port, "tok", DaemonClient.Tls.pinned(pinned));
        assertThrows(IOException.class, () -> health(c));
    }

    @Test
    void anExpiredPinnedCertificateIsRefused() throws Exception {
        KeyStore ks = newStore("old", "1", "2020/01/01 00:00:00");
        int port = serve(ks, "tok");
        X509Certificate cert = (X509Certificate) ks.getCertificate("jllm");
        assertTrue(cert.getNotAfter().before(new java.util.Date()));
        DaemonClient c = new DaemonClient(docker(), "127.0.0.1", port, "tok", DaemonClient.Tls.pinned(cert));
        assertThrows(IOException.class, () -> health(c));
    }

    @Test
    void certificateValidityIsTheLongerOfRetentionAndNinetyDaysCappedAt398() {
        assertEquals(90, ContainerRegistry.tlsDays(withRetention(0)));
        assertEquals(90, ContainerRegistry.tlsDays(withRetention(30)));
        assertEquals(200, ContainerRegistry.tlsDays(withRetention(200)));
        assertEquals(398, ContainerRegistry.tlsDays(withRetention(5000)));
    }

    private static HarnessConfig.Docker withRetention(int days) {
        var d = HarnessConfig.Docker.defaults();
        var c = d.cleanup();
        return d.toBuilder().cleanup(new HarnessConfig.Cleanup(c.idleMinutes(), c.action(), days,
                c.maxWorkspaceBytes(), c.maxImageBytes(), c.keepImages())).build();
    }

    @Test
    void aContainerWhoseCertificateLapsesSoonIsDueForRotation() {
        ContainerRegistry.Container c = new ContainerRegistry.Container("n", null, null, null, null, java.time.Clock.systemUTC());
        assertFalse(c.certExpiresWithin(ContainerRegistry.CERT_ROTATION_MARGIN), "no pinned certificate: never");
        c.certExpiry = java.time.Instant.now().plus(Duration.ofDays(1));
        assertFalse(c.certExpiresWithin(ContainerRegistry.CERT_ROTATION_MARGIN));
        c.certExpiry = java.time.Instant.now().plus(Duration.ofMinutes(5));
        assertTrue(c.certExpiresWithin(ContainerRegistry.CERT_ROTATION_MARGIN));
        c.certExpiry = java.time.Instant.now().minusSeconds(1);
        assertTrue(c.certExpiresWithin(ContainerRegistry.CERT_ROTATION_MARGIN));
    }

    @Test
    void pinningForcesHttpsEvenForAnHttpHostSpec() throws Exception {
        KeyStore ks = newStore("a");
        int port = serve(ks, "tok");
        X509Certificate cert = (X509Certificate) ks.getCertificate("jllm");
        DaemonClient c = new DaemonClient(docker(), "http://127.0.0.1", port, "tok", DaemonClient.Tls.pinned(cert));
        assertEquals(200, health(c));
    }

    @Test
    void fingerprintIsTheSha256OfTheEncoding() throws Exception {
        X509Certificate cert = (X509Certificate) newStore("a").getCertificate("jllm");
        String fp = AgentCertificate.fingerprint(cert);
        assertEquals(64, fp.length());
        assertTrue(fp.matches("[0-9a-f]+"));
        assertTrue(new AgentCertificate("t", cert).validFor(Duration.ofDays(1)));
        assertFalse(new AgentCertificate("t", cert).validFor(Duration.ofDays(60)), "expires in 30 days");
    }

    @Test
    void allowedClientsAreValidated() {
        assertEquals("10.0.0.0/8,2001:db8::/32,192.168.1.5",
                AllowedClients.join(List.of(" 10.0.0.0/8 ", "2001:db8::/32", "", "192.168.1.5")));
        assertEquals("", AllowedClients.join(List.of()));
        assertThrows(SandboxUnavailableException.class, () -> AllowedClients.join(List.of("10.0.0.0/33")));
        assertThrows(SandboxUnavailableException.class, () -> AllowedClients.join(List.of("example.org")));
        assertThrows(SandboxUnavailableException.class, () -> AllowedClients.join(List.of("10.0.0.0/x")));
    }

    @Test
    void bindAddressDefaultsDependOnTheDockerHostAndMustBeAnIp() {
        assertEquals("0.0.0.0", AllowedClients.bind("", true));
        assertEquals("127.0.0.1", AllowedClients.bind(null, false));
        assertEquals("10.1.2.3", AllowedClients.bind("10.1.2.3", true));
        assertThrows(SandboxUnavailableException.class, () -> AllowedClients.bind("my-host", true));
    }
}
