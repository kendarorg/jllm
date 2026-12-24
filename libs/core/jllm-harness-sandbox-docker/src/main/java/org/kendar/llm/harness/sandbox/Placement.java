package org.kendar.llm.harness.sandbox;

import org.kendar.llm.harness.HarnessConfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Where a chat's container lives: the settings in force for it (configuration plus the policy of its user), the docker
 * host, and the identity of the container (scope key, name, volume).
 *
 * @param docker     effective container settings (profile, scope, limits, network, cleanup)
 * @param dockerHost docker host override of the user; null: the main one
 * @param key        scope key: the chat id ({@code chat} scope), the user id ({@code user} scope); CLI: project hash
 *                   (plus the chat id in {@code chat} scope)
 * @param name       container name
 * @param volume     named volume mounted at {@code /workspace}; null: an anonymous one (or the project, CLI)
 * @param project    CLI: first 12 hex of the sha256 of the canonical project path (label), else null
 * @param projectPath CLI: the canonical project path itself (label {@code jllm.path}, shown by {@code /status}), else null
 * @param userId     owner user, null when unknown
 * @param userScope  one container for all the chats of the user, each in {@code /workspace/<chatId>}
 */
record Placement(HarnessConfig.Docker docker, String dockerHost, String key, String name, String volume,
                 String project, String projectPath, String userId, boolean userScope, String slot) {

    /** The slot of the dedicated container of the container script engine. */
    static final String SCRIPT_SLOT = "js";

    /**
     * The same owner with a dedicated container from {@code image}: own name and registry key, no volume content, no
     * backups and no workspace quota (its clean-up is a plain removal). Labels still carry the owner and user, so the
     * sweeps that go by owner (orphans, user drop or stop) cover it.
     */
    Placement dedicated(String image) {
        HarnessConfig.Cleanup c = docker.cleanup();
        HarnessConfig.Docker d = docker.toBuilder().image(image)
                .cleanup(c == null ? null : new HarnessConfig.Cleanup(c.idleMinutes(), "remove", c.retentionDays(), 0, 0, 0)).build();
        return new Placement(d, dockerHost, key, name + "-" + SCRIPT_SLOT, null, project, projectPath, userId, userScope,
                SCRIPT_SLOT);
    }

    /** Key of the container in the registry (and its lease): the owner key, plus the slot of a dedicated container. */
    String slotKey() {
        return slot == null ? key : key + "#" + slot;
    }

    /** The id when it is a valid chat id (so a valid docker name part), else a hash of it. */
    static String safe(String id) {
        return id.matches("[A-Za-z0-9._-]{1,64}") && !id.contains("..") ? id : hash(id).substring(0, 16);
    }

    /**
     * As {@link #safe(String)}, with {@code installationId} mixed in first: two installations (for example a staging
     * and a production deployment sharing one Docker host) that hand out the same chat or user id never produce the
     * same container or volume name. The installation id and the id stay readable in the name when their combination
     * is itself a valid docker name part, else the whole thing is hashed together (so the installation id cannot be
     * stripped back off to recover the collision).
     */
    static String scoped(String installationId, String id) {
        String combined = installationId + "-" + id;
        return combined.matches("[A-Za-z0-9._-]{1,64}") && !combined.contains("..")
                ? combined : hash(installationId + '\u0000' + id).substring(0, 16);
    }

    static String hash(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Docker settings: the hardened profile has no network unless it was granted. */
    boolean noNetwork() {
        return docker.hardened() && !"default".equalsIgnoreCase(docker.network());
    }

    /** Key of the owner of the backups: {@code chat/<id>} or {@code user/<id>}. */
    String ownerKey() {
        return (userScope ? "user/" : "chat/") + key;
    }
}
