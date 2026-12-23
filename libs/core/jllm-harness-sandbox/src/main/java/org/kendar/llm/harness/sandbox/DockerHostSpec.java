package org.kendar.llm.harness.sandbox;

/**
 * A docker host an admin allows: where it is and how its sandbox daemons are trusted. Entries come from the admin
 * allowlist; a user is only ever pointed at one of them, never at a free URL.
 *
 * @param name               allowlist name
 * @param host               docker endpoint ({@code tcp://host:2376}, {@code ssh://user@host}, {@code unix://...})
 * @param trustStore         truststore (PKCS12 or JKS file) for the https sandbox daemons on this host; null: the JVM's
 * @param trustStorePassword its password, already resolved from the {@code env:NAME} reference of the admin config; null: none
 * @param allowInsecure      plain http to the sandbox daemons of this host (trusted network only)
 */
public record DockerHostSpec(String name, String host, String trustStore, String trustStorePassword,
                             boolean allowInsecure) {

    public DockerHostSpec {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("A docker host needs an endpoint");
        host = host.strip();
        trustStore = trustStore == null || trustStore.isBlank() ? null : trustStore.strip();
        trustStorePassword = trustStorePassword == null || trustStorePassword.isBlank() ? null : trustStorePassword;
    }
}
