package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.snapshot.SnapshotFile;
import org.kendar.llm.snapshot.SnapshotKeys;
import org.kendar.llm.snapshot.SnapshotSettings;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The snapshot store an administrator chooses: the default local folder, a store that cannot be opened is refused
 * and the one in force stays, the newest workspaces move into a new store, and another node follows the change.
 */
class SnapshotStoreSettingsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    private final String key = SnapshotKeys.generate();
    private final Function<String, String> env = Map.of(SnapshotSettings.KEY_ENV, key)::get;

    private static byte[] zip(String name, String text) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            z.putNextEntry(new ZipEntry(name));
            z.write(text.getBytes());
            z.closeEntry();
        }
        return bos.toByteArray();
    }

    @Test
    void withoutStoredSettingsItIsTheLocalFolderUnderTheChats() throws IOException {
        Path chats = Files.createDirectories(tmp.resolve("chats"));
        var s = new SnapshotStoreSettings(null, chats, null, null, k -> null);
        assertEquals("local", s.current().backend());
        assertFalse(s.editable());
        s.snapshots().store().save("chat/c1", new ByteArrayInputStream(zip("a.txt", "x")));
        assertTrue(Files.isDirectory(chats.resolve(".snapshots/chat/c1")));
        assertTrue(Files.isRegularFile(chats.resolve(".snapshot-key")), "a generated key, as no key is set");
        assertTrue(s.status().ok());
        assertFalse(s.status().keyFromEnv());
    }

    @Test
    void aStoreThatCannotBeUsedIsRefusedAndTheOneInForceStays() throws IOException {
        Path chats = Files.createDirectories(tmp.resolve("chats"));
        var s = new SnapshotStoreSettings(new FileSettingsSink(tmp.resolve("settings.json")), chats, null, null,
                k -> k.equals("SK") ? "secret" : env.apply(k));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> s.put(JSON.readTree(
                "{\"backend\":\"s3\",\"s3\":{\"endpoint\":\"http://127.0.0.1:1\",\"bucket\":\"b\",\"accessKey\":\"a\","
                        + "\"secretKey\":\"env:SK\"}}"), true));
        assertTrue(e.getMessage().contains("cannot be used"), e.getMessage());
        assertEquals("local", s.current().backend());
        assertThrows(IllegalArgumentException.class, () -> s.put(JSON.readTree(
                "{\"backend\":\"s3\",\"s3\":{\"endpoint\":\"http://m:9000\",\"bucket\":\"b\",\"accessKey\":\"a\","
                        + "\"secretKey\":\"plain-secret\"}}"), true), "a secret is never stored");
    }

    @Test
    void aNewStoreGetsTheNewestWorkspacesAndTheOtherNodeFollows() throws IOException {
        Path settings = tmp.resolve("settings.json");
        FileSettingsSink sinkA = new FileSettingsSink(settings);
        FileSettingsSink sinkB = new FileSettingsSink(settings);
        var a = new SnapshotStoreSettings(sinkA, Files.createDirectories(tmp.resolve("a")), null, null, env);
        var b = new SnapshotStoreSettings(sinkB, Files.createDirectories(tmp.resolve("b")), null, null, env);
        a.snapshots().store().save("chat/c1", new ByteArrayInputStream(zip("old.txt", "one")));
        a.snapshots().store().save("chat/c1", new ByteArrayInputStream(zip("new.txt", "two")));

        Path shared = tmp.resolve("shared");
        int copied = a.put(JSON.readTree("{\"backend\":\"local\",\"local\":{\"path\":\""
                + shared.toString().replace("\\", "\\\\") + "\"},\"perStep\":false}"), true);
        assertEquals(1, copied);
        assertFalse(a.snapshots().policy().perStep());
        var latest = a.snapshots().store().latest("chat/c1").orElseThrow();
        try (SnapshotFile f = a.snapshots().store().restore("chat/c1", latest.id());
             ZipInputStream z = new ZipInputStream(f.open())) {
            assertEquals("new.txt", z.getNextEntry().getName(), "the newest workspace was copied");
        }

        sinkB.reload(); // what the settings signal does on the other node
        assertEquals(a.current(), b.current());
        assertEquals(latest.id(), b.snapshots().store().latest("chat/c1").orElseThrow().id(), "same store, same key");
    }

    @Test
    void anInvalidStoredSectionStopsTheStartWithTheReason() throws IOException {
        FileSettingsSink sink = new FileSettingsSink(tmp.resolve("settings.json"));
        sink.put(SnapshotStoreSettings.SECTION, JSON.readTree("{\"backend\":\"restic\",\"restic\":{\"repository\":\"/r\"}}"));
        Path chats = Files.createDirectories(tmp.resolve("chats"));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new SnapshotStoreSettings(sink, chats, null, null, k -> null));
        assertTrue(e.getMessage().contains(SnapshotSettings.KEY_ENV), e.getMessage());
    }

    @Test
    void retentionKeepsTheNewestAndDropsTheLinks() throws IOException {
        Path chats = Files.createDirectories(tmp.resolve("chats"));
        var s = new SnapshotStoreSettings(new FileSettingsSink(tmp.resolve("settings.json")), chats, null, null, env);
        s.put(JSON.readTree("{\"backend\":\"local\",\"retention\":{\"keepLast\":1,\"maxAgeDays\":0}}"), false);
        var store = s.snapshots().store();
        var first = store.save("chat/c1", new ByteArrayInputStream(zip("a.txt", "1")));
        store.save("chat/c1", new ByteArrayInputStream(zip("a.txt", "2")));
        s.snapshots().links().record(new org.kendar.llm.snapshot.SnapshotLink("c1", 3, "step", "chat/c1", first.id(),
                "local", first.createdAt(), first.size(), first.added(), 1));
        s.retentionPass();
        assertEquals(1, store.list("chat/c1").size());
        assertTrue(s.snapshots().links().ofChat("c1").isEmpty());
    }
}
