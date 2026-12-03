package org.kendar.llm.web.commons.users;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor;
import org.kendar.llm.harness.sandbox.RoutedSandboxExecutor;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * What the web API needs of the container runner: the workspace backups (to download) and the scope migration. The
 * default implementation ({@link #of}) reaches the runner of the harness; without one (no container runner) it answers
 * nothing and migrates nothing.
 */
public interface SandboxBackend {

    /** Scope of the roles that name none: the configured default ({@code chat} or {@code user}). */
    String defaultScope();

    /** Owner key of the backup of the chat's container: {@code chat/<id>} or {@code user/<id>}; null when there is no runner. */
    String backupOwnerOf(String chatId);

    /** The stored backup of an owner; empty when none. */
    Optional<RemoteExecSandboxExecutor.BackupInfo> backupInfo(String ownerKey);

    /** The tarball of an owner, to be closed by the caller. @throws java.nio.file.NoSuchFileException when there is none */
    InputStream openBackup(String ownerKey) throws IOException;

    /** Owner keys that have a stored backup (web backup). */
    List<String> backupOwners();

    /** Stores a tarball taken from a web backup as the backup of the owner. @throws IOException when there is no runner */
    void importBackup(String ownerKey, String userId, InputStream zip) throws IOException;

    /** Backs the container of the chat up now; the text says what happened. */
    String backupNow(String chatId);

    /** See {@link RemoteExecSandboxExecutor#migrateScope}. */
    RemoteExecSandboxExecutor.Migration migrate(String userId, List<String> chatIds, String from, String to);

    /** The backend of the harness's container runner; the runner is looked up at each call (it may not exist). */
    static SandboxBackend of(AgentHarness harness) {
        return new SandboxBackend() {
            private RemoteExecSandboxExecutor runner() {
                return harness.sandbox() instanceof RoutedSandboxExecutor r && r.docker() instanceof RemoteExecSandboxExecutor e
                        ? e : null;
            }

            @Override
            public String defaultScope() {
                RemoteExecSandboxExecutor r = runner();
                return r == null ? "chat" : r.defaultScope();
            }

            @Override
            public String backupOwnerOf(String chatId) {
                RemoteExecSandboxExecutor r = runner();
                return r == null ? null : r.backupOwnerOf(chatId);
            }

            @Override
            public Optional<RemoteExecSandboxExecutor.BackupInfo> backupInfo(String ownerKey) {
                RemoteExecSandboxExecutor r = runner();
                return r == null ? Optional.empty() : r.backupInfo(ownerKey);
            }

            @Override
            public InputStream openBackup(String ownerKey) throws IOException {
                RemoteExecSandboxExecutor r = runner();
                if (r == null) throw new java.nio.file.NoSuchFileException(ownerKey);
                return r.openBackup(ownerKey);
            }

            @Override
            public List<String> backupOwners() {
                RemoteExecSandboxExecutor r = runner();
                return r == null ? List.of() : r.backupOwners();
            }

            @Override
            public void importBackup(String ownerKey, String userId, InputStream zip) throws IOException {
                RemoteExecSandboxExecutor r = runner();
                if (r == null) throw new IOException("No container runner: the sandbox workspaces cannot be restored");
                r.importBackup(ownerKey, userId, zip);
            }

            @Override
            public String backupNow(String chatId) {
                RemoteExecSandboxExecutor r = runner();
                return r == null ? "No container runner." : r.backup(chatId);
            }

            @Override
            public RemoteExecSandboxExecutor.Migration migrate(String userId, List<String> chatIds, String from, String to) {
                RemoteExecSandboxExecutor r = runner();
                return r == null ? new RemoteExecSandboxExecutor.Migration(List.of(), List.of(), List.of())
                        : r.migrateScope(userId, chatIds, from, to);
            }
        };
    }
}
