package org.kendar.llm.web;

import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor;
import org.kendar.llm.web.commons.users.SandboxBackend;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** A container runner stand-in: owner keys by the chat's scope, stored archives and a log of the migrations. */
final class FakeSandboxBackend implements SandboxBackend {

    /** Per chat id the user that owns its container, set by the test. */
    final Map<String, String> userOf = new HashMap<>();
    /** The scope the fake runner places chats in ({@code chat} or {@code user}). */
    volatile String scope = "chat";
    final Map<String, byte[]> archives = new HashMap<>();
    final Map<String, String> archiveUser = new HashMap<>();
    final List<String> migrations = new ArrayList<>();
    volatile Function<String, RemoteExecSandboxExecutor.Migration> result =
            k -> new RemoteExecSandboxExecutor.Migration(List.of(k), List.of(), List.of());

    @Override
    public String defaultScope() {
        return "chat";
    }

    @Override
    public String backupOwnerOf(String chatId) {
        return "user".equals(scope) ? "user/" + userOf.get(chatId) : "chat/" + chatId;
    }

    @Override
    public Optional<RemoteExecSandboxExecutor.BackupInfo> backupInfo(String ownerKey) {
        byte[] a = archives.get(ownerKey);
        return a == null ? Optional.empty()
                : Optional.of(new RemoteExecSandboxExecutor.BackupInfo(ownerKey, a.length, 1L, archiveUser.get(ownerKey)));
    }

    @Override
    public InputStream openBackup(String ownerKey) throws IOException {
        byte[] a = archives.get(ownerKey);
        if (a == null) throw new java.nio.file.NoSuchFileException(ownerKey);
        return new ByteArrayInputStream(a);
    }

    @Override
    public List<String> backupOwners() {
        return new ArrayList<>(archives.keySet());
    }

    @Override
    public void importBackup(String ownerKey, String userId, InputStream zip) throws IOException {
        archives.put(ownerKey, zip.readAllBytes());
        archiveUser.put(ownerKey, userId);
    }

    @Override
    public String backupNow(String chatId) {
        String key = backupOwnerOf(chatId);
        archives.putIfAbsent(key, "fresh".getBytes(StandardCharsets.UTF_8));
        archiveUser.putIfAbsent(key, userOf.get(chatId));
        return "Backed up " + key;
    }

    @Override
    public RemoteExecSandboxExecutor.Migration migrate(String userId, List<String> chatIds, String from, String to) {
        migrations.add(userId + ":" + from + "->" + to + ":" + chatIds);
        return result.apply(userId);
    }

    /** The hosts recovered, in order. */
    final List<String> recovered = new ArrayList<>();
    /** What {@link #hostEmpty} answers. */
    volatile boolean empty = true;

    @Override
    public List<RemoteExecSandboxExecutor.Recovered> recoverHost(String host) {
        recovered.add(host);
        return List.of(new RemoteExecSandboxExecutor.Recovered("user/u1", "jllm-web-user-u1", "s1"));
    }

    @Override
    public boolean hostEmpty(String host) {
        return empty;
    }
}
