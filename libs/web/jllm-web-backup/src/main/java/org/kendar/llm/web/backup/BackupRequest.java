package org.kendar.llm.web.backup;

import java.util.Set;

/**
 * What a backup takes. The configuration sections (settings, roles, users, skills, plugin storage) are always
 * included unless {@code sections} narrows them.
 *
 * @param includeSecrets per-user and shared tokens, encrypted under {@code passphrase} (never the instance key)
 * @param encryptArchive the whole archive is encrypted under {@code passphrase} ({@link ArchiveCrypto}); default off
 * @param includeChats   the chats with their history ({@code chats/}), separate so a restore can skip it
 * @param includeFiles   workspaces, uploaded files and the newest container workspace snapshots ({@code files/}); can be big
 * @param sections       subset of the configuration sections; null or empty = all
 */
public record BackupRequest(boolean includeSecrets, char[] passphrase, boolean encryptArchive, boolean includeChats, boolean includeFiles,
                            Set<String> sections) {

    /** The sections every backup is made of, in order. */
    public static final java.util.List<String> CONFIG = java.util.List.of("settings", "roles", "users", "skills", "plugin-storage");

    public static BackupRequest configOnly() {
        return new BackupRequest(false, null, false, false, false, null);
    }

    boolean wants(String section) {
        return sections == null || sections.isEmpty() || sections.contains(section);
    }
}
