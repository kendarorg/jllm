package org.kendar.llm.harness.sandbox;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Date;

/**
 * Trusts exactly one certificate, by SHA-256 of its encoding. Being an {@link X509ExtendedTrustManager} the JDK does no
 * host name check on top: the sandbox certificate is {@code CN=jllm-sandbox} with no SAN, and the address of a
 * published port is whatever the docker host is called. Only {@code notAfter} is checked (the clock of the
 * container may be ahead of this one, so {@code notBefore} is not).
 */
final class PinnedTrustManager extends X509ExtendedTrustManager {

    private final byte[] pinned;
    private final Date notAfter;

    PinnedTrustManager(X509Certificate cert) {
        try {
            this.pinned = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalArgumentException(e);
        }
        this.notAfter = cert.getNotAfter();
    }

    private void check(X509Certificate[] chain) throws CertificateException {
        if (chain == null || chain.length == 0) throw new CertificateException("No certificate presented");
        try {
            byte[] got = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
            if (!MessageDigest.isEqual(pinned, got)) {
                throw new CertificateException("The sandbox daemon presented another certificate than the pinned one");
            }
        } catch (java.security.GeneralSecurityException e) {
            throw new CertificateException(e);
        }
        if (new Date().after(notAfter)) throw new CertificateException("The pinned sandbox certificate has expired");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        check(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        check(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        check(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("Not a server");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        throw new CertificateException("Not a server");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        throw new CertificateException("Not a server");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}
