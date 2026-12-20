package org.kendar.llm.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotSettingsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;

    private static JsonNode json(String s) throws IOException {
        return JSON.readTree(s);
    }

    @Test
    void absentMeansALocalFolderWithPerStepSnapshots() throws IOException {
        SnapshotSettings s = SnapshotSettings.parse(null);
        assertEquals("local", s.backend());
        assertTrue(s.perStep());
        try (WorkspaceSnapshotStore store = s.open(dir.resolve("snaps"), dir.resolve(".snapshot-key"), k -> null)) {
            assertInstanceOf(LocalSnapshotStore.class, store);
            store.ping();
        }
    }

    @Test
    void s3SecretsMustBeReferences() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> SnapshotSettings.parse(json(
                "{\"backend\":\"s3\",\"s3\":{\"endpoint\":\"http://m:9000\",\"bucket\":\"b\",\"accessKey\":\"a\",\"secretKey\":\"plain\"}}")));
        assertTrue(e.getMessage().contains("env:NAME"), e.getMessage());
    }

    @Test
    void resticSecretsMustBeReferencesButOtherVariablesMayBeValues() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> SnapshotSettings.parse(json(
                "{\"backend\":\"restic\",\"restic\":{\"repository\":\"/r\",\"env\":{\"AWS_SECRET_ACCESS_KEY\":\"x\"}}}")));
        SnapshotSettings ok = SnapshotSettings.parse(json(
                "{\"backend\":\"restic\",\"restic\":{\"repository\":\"/r\",\"env\":{\"AWS_SECRET_ACCESS_KEY\":\"env:S\",\"AWS_DEFAULT_REGION\":\"eu-west-1\"}}}"));
        assertEquals(Map.of("AWS_SECRET_ACCESS_KEY", "env:S", "AWS_DEFAULT_REGION", "eu-west-1"), ok.restic().env());
    }

    @Test
    void unknownFieldsAndBackendsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> SnapshotSettings.parse(json("{\"backend\":\"ftp\"}")));
        assertThrows(IllegalArgumentException.class, () -> SnapshotSettings.parse(json("{\"bakend\":\"local\"}")));
        assertThrows(IllegalArgumentException.class, () -> SnapshotSettings.parse(json("{\"backend\":\"s3\"}")));
    }

    @Test
    void s3AndResticNeedTheKey() throws IOException {
        SnapshotSettings s = SnapshotSettings.parse(json(
                "{\"backend\":\"s3\",\"s3\":{\"endpoint\":\"http://m:9000\",\"bucket\":\"b\",\"accessKey\":\"a\",\"secretKey\":\"env:S\"}}"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> s.open(dir, dir.resolve("k"), k -> k.equals("S") ? "secret" : null));
        assertTrue(e.getMessage().contains(SnapshotSettings.KEY_ENV), e.getMessage());
        String key = SnapshotKeys.generate();
        try (WorkspaceSnapshotStore store = s.open(dir, dir.resolve("k"), k -> switch (k) {
            case "S" -> "secret";
            case SnapshotSettings.KEY_ENV -> key;
            default -> null;
        })) {
            assertEquals("s3", store.backend());
        }
    }

    @Test
    void aMissingReferenceIsNamed() throws IOException {
        SnapshotSettings s = SnapshotSettings.parse(json(
                "{\"backend\":\"s3\",\"s3\":{\"endpoint\":\"http://m:9000\",\"bucket\":\"b\",\"accessKey\":\"a\",\"secretKey\":\"env:MISSING_ONE\"}}"));
        String key = SnapshotKeys.generate();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> s.open(dir, dir.resolve("k"), k -> k.equals(SnapshotSettings.KEY_ENV) ? key : null));
        assertTrue(e.getMessage().contains("MISSING_ONE"), e.getMessage());
    }

    @Test
    void jsonRoundTrips() throws IOException {
        SnapshotSettings s = SnapshotSettings.parse(json("{\"backend\":\"restic\",\"restic\":{\"repository\":\"/r\","
                + "\"command\":[\"restic\",\"-v\"]},\"retention\":{\"keepLast\":5,\"maxAgeDays\":2},\"perStep\":false}"));
        assertEquals(s, SnapshotSettings.parse(s.toJson()));
        assertEquals(List.of("restic", "-v"), s.restic().command());
        assertFalse(s.policy().perStep());
        assertEquals(new SnapshotRetention(5, 2), s.retention());
    }

    @Test
    void retentionNeverDropsTheNewest() {
        long now = 100L * 86_400_000L;
        List<Snapshot> all = List.of(new Snapshot("chat/a", "3", now - 3 * 86_400_000L, 0, 0),
                new Snapshot("chat/a", "1", now - 90 * 86_400_000L, 0, 0),
                new Snapshot("chat/a", "2", now - 10 * 86_400_000L, 0, 0));
        assertEquals(List.of("2", "1"), new SnapshotRetention(0, 5).expired(all, now).stream().map(Snapshot::id).toList());
        assertEquals(List.of("1"), new SnapshotRetention(2, 0).expired(all, now).stream().map(Snapshot::id).toList());
        assertEquals(List.of(), new SnapshotRetention(0, 1).expired(all.subList(1, 2), now));
    }
}
