package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FileBackupRecordStoreTest {

    @TempDir
    Path tmp;

    private FileBackupRecordStore store() {
        return new FileBackupRecordStore(k -> tmp.resolve("chat-1/.jllm"), tmp);
    }

    @Test
    void aRecordIsWrittenAndReadWithoutLeftovers() throws Exception {
        BackupRecord r = new BackupRecord("img", "snap", "local", 1, 2, "u");
        store().put("chat/chat-1", r);
        assertEquals(r, store().get("chat/chat-1").orElseThrow());
        try (var s = Files.list(tmp.resolve("chat-1/.jllm"))) {
            assertEquals(1, s.count(), "no temporary file is left");
        }
    }

    @Test
    void noRecordIsEmpty() {
        assertTrue(store().get("chat/chat-1").isEmpty());
    }

    @Test
    void aCorruptRecordIsNotMistakenForNoRecord() throws Exception {
        Files.createDirectories(tmp.resolve("chat-1/.jllm"));
        Files.writeString(tmp.resolve("chat-1/.jllm").resolve(FileBackupRecordStore.FILE), "{not json");
        var e = assertThrows(BackupRecordStore.CorruptRecordException.class, () -> store().get("chat/chat-1"));
        assertTrue(e.getMessage().contains("chat/chat-1"), e.getMessage());
    }
}
