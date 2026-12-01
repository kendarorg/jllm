package org.kendar.llm.harness.sandbox;

import org.kendar.llm.harness.HarnessConfig;

/**
 * What an admin decides for one user or chat on top of the configured defaults (web: per user and per role). Null
 * fields keep the configuration's value. A looser setting than the default (hardened profile with {@code network}
 * {@code default}) is an explicit grant.
 *
 * @param profile    {@code standard} or {@code hardened}
 * @param scope      {@code chat} or {@code user}
 * @param network    hardened profile: {@code none} or {@code default}
 * @param dockerHost docker host of this user (an entry of the admin allowlist, also the main one when the admin names
 *                   one); null: the DOCKER_HOST of the process
 * @param cleanup    what happens to the idle container (the policy of the role the user acts under)
 * @param image      the image reference (pinned by digest when the admin gave one) the role's default names, taken from
 *                   the admin's allowed list; null: the configured default image
 */
public record SandboxPolicy(String profile, String scope, String memory, String cpus, Integer pidsLimit,
                            String network, DockerHostSpec dockerHost, HarnessConfig.Cleanup cleanup, String image) {

    private static final SandboxPolicy NONE = new SandboxPolicy(null, null, null, null, null, null, null, null, null);

    /** No override at all. */
    public static SandboxPolicy none() {
        return NONE;
    }

    /** The endpoint of the docker host; null: the process's own. */
    public String hostAddress() {
        return dockerHost == null ? null : dockerHost.host();
    }

    /** The container settings with this policy on top of {@code d}. */
    public HarnessConfig.Docker over(HarnessConfig.Docker d) {
        return new HarnessConfig.Docker(d.binary(), image != null ? image : d.image(), memory != null ? memory : d.memory(),
                cpus != null ? cpus : d.cpus(), pidsLimit != null ? pidsLimit : d.pidsLimit(), d.user(),
                network != null ? network : d.network(), d.remote(), d.remoteHost(),
                dockerHost != null ? dockerHost.allowInsecure() : d.allowInsecure(),
                dockerHost != null && dockerHost.trustStore() != null ? dockerHost.trustStore() : d.trustStore(),
                dockerHost != null && dockerHost.trustStorePassword() != null ? dockerHost.trustStorePassword()
                        : d.trustStorePassword(), profile != null ? profile : d.profile(),
                scope != null ? scope : d.scope(), cleanup != null ? cleanup : d.cleanup(), d.tlsCert(), d.tlsKey(), d.bindAddress(),
                d.allowedClients());
    }
}
