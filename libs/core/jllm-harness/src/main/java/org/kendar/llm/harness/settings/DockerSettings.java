package org.kendar.llm.harness.settings;

import org.kendar.llm.harness.HarnessConfig;

/**
 * Same names and meaning as {@link HarnessConfig.Docker}; unset values keep the defaults.
 *
 * @param profile {@code standard} or {@code hardened}
 * @param scope   {@code chat} or {@code user}
 * @param cleanup what happens to idle containers
 * @param runtime OCI runtime for the containers ({@code --runtime}, e.g. {@code runsc}, {@code kata}); empty = the Docker default
 * @param seccompProfile path of a seccomp profile JSON file ({@code --security-opt seccomp=}); empty = the Docker
 *                       default. Not validated beyond trimming: the file must exist wherever the container is
 *                       created, which may be a remote Docker host
 * @param apparmorProfile name of an AppArmor profile already loaded on the Docker host
 *                        ({@code --security-opt apparmor=}); empty = no profile
 */
public record DockerSettings(String binary, String image, String memory, String cpus, Integer pidsLimit, String user,
                             String network, Boolean remote, String remoteHost,
                             Boolean allowInsecure, String trustStore, String trustStorePassword,
                             String profile, String scope, CleanupSettings cleanup,
                             String tlsCert, String tlsKey, String bindAddress, java.util.List<String> allowedClients,
                             String runtime, String seccompProfile, String apparmorProfile) {

    /** {@code sandbox.docker.cleanup}: unset values keep the defaults. */
    public record CleanupSettings(Integer idleMinutes, String action, Integer retentionDays, Long maxWorkspaceBytes,
                                  Long maxImageBytes, Integer keepImages) {

        HarnessConfig.Cleanup over(HarnessConfig.Cleanup d) {
            return new HarnessConfig.Cleanup(idleMinutes != null ? idleMinutes : d.idleMinutes(),
                    notBlank(action, d.action()), retentionDays != null ? retentionDays : d.retentionDays(),
                    maxWorkspaceBytes != null ? maxWorkspaceBytes : d.maxWorkspaceBytes(),
                    maxImageBytes != null ? maxImageBytes : d.maxImageBytes(),
                    keepImages != null ? keepImages : d.keepImages());
        }
    }

    HarnessConfig.Docker over(HarnessConfig.Docker d) {
        return d.toBuilder().binary(notBlank(binary, d.binary())).image(notBlank(image, d.image()))
                .memory(notBlank(memory, d.memory())).cpus(notBlank(cpus, d.cpus()))
                .pidsLimit(pidsLimit != null ? pidsLimit : d.pidsLimit())
                .user(notBlank(user, d.user())).network(notBlank(network, d.network()))
                .remote(remote != null ? remote : d.remote()).remoteHost(notBlank(remoteHost, d.remoteHost()))
                .allowInsecure(allowInsecure != null ? allowInsecure : d.allowInsecure())
                .trustStore(notBlank(trustStore, d.trustStore()))
                .trustStorePassword(notBlank(trustStorePassword, d.trustStorePassword()))
                .profile(notBlank(profile, d.profile())).scope(notBlank(scope, d.scope()))
                .cleanup(cleanup != null ? cleanup.over(d.cleanup()) : d.cleanup())
                .tlsCert(notBlank(tlsCert, d.tlsCert())).tlsKey(notBlank(tlsKey, d.tlsKey()))
                .bindAddress(notBlank(bindAddress, d.bindAddress()))
                .allowedClients(allowedClients != null ? allowedClients : d.allowedClients())
                .runtime(notBlank(runtime, d.runtime()))
                .seccompProfile(notBlank(seccompProfile, d.seccompProfile()))
                .apparmorProfile(notBlank(apparmorProfile, d.apparmorProfile())).build();
    }

    private static String notBlank(String v, String d) {
        return v == null || v.isBlank() ? d : v;
    }
}
