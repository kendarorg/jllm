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

    /** The newest workspace snapshot of an owner; empty when none. */
    Optional<RemoteExecSandboxExecutor.BackupInfo> backupInfo(String ownerKey);

    /**
     * The newest workspace of an owner as a zip, to be closed by the caller.
     *
     * @throws java.nio.file.NoSuchFileException when there is none
     */
    InputStream openBackup(String ownerKey) throws IOException;

    /** Owner keys that have a workspace snapshot (web backup). */
    List<String> backupOwners();

    /** Stores a workspace zip taken from a web backup as the newest snapshot of the owner. @throws IOException when there is no runner */
    void importBackup(String ownerKey, String userId, InputStream zip) throws IOException;

    /** Backs the container of the chat up now; the text says what happened. */
    String backupNow(String chatId);

    /** See {@link RemoteExecSandboxExecutor#migrateScope}. */
    RemoteExecSandboxExecutor.Migration migrate(String userId, List<String> chatIds, String from, String to);

    /**
     * A docker host (endpoint) is lost: see {@link RemoteExecSandboxExecutor#recoverHost}; the other nodes of a shared
     * cluster forget its containers too. Empty when there is no container runner.
     */
    List<RemoteExecSandboxExecutor.Recovered> recoverHost(String host);

    /** Whether the host answers and holds no sandbox container nor volume; false without a container runner. */
    boolean hostEmpty(String host);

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
                org.kendar.llm.snapshot.SnapshotFile f = r.openBackup(ownerKey);
                try {
                    return new java.io.FilterInputStream(f.open()) {
                        @Override
                        public void close() throws IOException {
                            try {
                                super.close();
                            } finally {
                                f.close(); // the restored temporary file goes with the stream
                            }
                        }
                    };
                } catch (IOException | RuntimeException e) {
                    f.close();
                    throw e;
                }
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

            @Override
            public List<RemoteExecSandboxExecutor.Recovered> recoverHost(String host) {
                RemoteExecSandboxExecutor r = runner();
                if (r == null) return List.of();
                List<RemoteExecSandboxExecutor.Recovered> out = r.recoverHost(host);
                harness.services().lookup(org.kendar.llm.cluster.Cluster.class)
                        .filter(org.kendar.llm.cluster.Cluster::shared)
                        .ifPresent(c -> c.signals().publish(org.kendar.llm.web.commons.HarnessFactory.HOST_SIGNAL, host));
                return out;
            }

            @Override
            public boolean hostEmpty(String host) {
                RemoteExecSandboxExecutor r = runner();
                return r != null && r.hostEmpty(host);
            }
        };
    }
}
