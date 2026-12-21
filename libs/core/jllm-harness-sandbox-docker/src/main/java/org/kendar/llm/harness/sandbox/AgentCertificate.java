package org.kendar.llm.harness.sandbox;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * What the daemon of a container made for itself at start: its token and, when it serves a generated certificate,
 * that certificate. Both are read through {@code docker exec} from the daemon's tmpfs directory, so the Docker API
 * channel is the trust root: neither is in the container's environment, in {@code docker inspect} or in a committed
 * image.
 *
 * @param token       the value of {@code X-Jllm-Token}
 * @param certificate the self-signed certificate to pin; null when the daemon serves plain http or operator files
 */
record AgentCertificate(String token, X509Certificate certificate) {

    /** Where the daemon writes its secrets (tmpfs, mode 0600). */
    static final String STATE_DIR = "/dev/shm/jllm";

    /** SHA-256 of the DER encoding, lower-case hex: what is pinned. */
    String fingerprint() {
        return certificate == null ? null : fingerprint(certificate);
    }

    static String fingerprint(X509Certificate c) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(c.getEncoded()));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True when the certificate is missing or still valid {@code margin} from now. */
    boolean validFor(Duration margin) {
        return certificate == null || certificate.getNotAfter().toInstant().isAfter(Instant.now().plus(margin));
    }

    /**
     * Polls until the daemon has written its token (it does that last, after the certificate).
     *
     * @param wantCertificate also read and parse {@code cert.pem}
     * @return null when the container stops or nothing appears within {@code wait}
     */
    static AgentCertificate read(DockerEndpoint ep, String container, boolean wantCertificate, Duration wait)
            throws IOException {
        long end = System.nanoTime() + wait.toNanos();
        while (true) {
            DockerCommandRunner.Result t = ep.run("exec", container, "cat", STATE_DIR + "/token");
            if (t.exitCode() == 0 && !t.stdout().isBlank()) {
                String token = t.stdout().strip();
                if (!wantCertificate) return new AgentCertificate(token, null);
                DockerCommandRunner.Result c = ep.run("exec", container, "cat", STATE_DIR + "/cert.pem");
                if (c.exitCode() == 0) return new AgentCertificate(token, parse(c.stdout()));
            }
            if (System.nanoTime() >= end) return null;
            JsonNode st = ep.inspect(container);
            if (st == null || !st.path("State").path("Running").asBoolean(false)) return null;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted", e);
            }
        }
    }

    static X509Certificate parse(String pem) throws IOException {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IOException("The sandbox daemon's certificate cannot be read: " + e.getMessage(), e);
        }
    }
}
