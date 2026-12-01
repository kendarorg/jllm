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
        var b = d.toBuilder();
        if (image != null) b.image(image);
        if (memory != null) b.memory(memory);
        if (cpus != null) b.cpus(cpus);
        if (pidsLimit != null) b.pidsLimit(pidsLimit);
        if (network != null) b.network(network);
        if (dockerHost != null) b.allowInsecure(dockerHost.allowInsecure());
        if (dockerHost != null && dockerHost.trustStore() != null) b.trustStore(dockerHost.trustStore());
        if (dockerHost != null && dockerHost.trustStorePassword() != null) b.trustStorePassword(dockerHost.trustStorePassword());
        if (profile != null) b.profile(profile);
        if (scope != null) b.scope(scope);
        if (cleanup != null) b.cleanup(cleanup);
        return b.build();
    }
}
