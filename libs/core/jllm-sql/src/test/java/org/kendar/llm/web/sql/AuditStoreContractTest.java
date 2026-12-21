package org.kendar.llm.web.sql;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kendar.llm.audit.FileAuditStore;
import org.kendar.llm.harness.audit.AuditChain;
import org.kendar.llm.harness.audit.AuditHead;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;
import org.kendar.llm.harness.audit.AuditWriteException;
import org.kendar.llm.harness.audit.SequencedAuditStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The behaviour every {@link AuditStore} must show, run on the file store (a temp directory) and on the SQL store
 * (SQLite file): order, filters, paging, the chain across reopen, tamper detection and retention.
 */
class AuditStoreContractTest {

    @TempDir
    Path tmp;

    private SqlStores sql;
    private AuditStore store;

    @AfterEach
    void close() {
        if (store != null) store.close();
        if (sql != null) sql.close();
    }

    private AuditStore open(String kind) {
        if (store != null) store.close();
        if (sql != null) sql.close();
        sql = null;
        if (kind.equals("file")) {
            store = new FileAuditStore(tmp.resolve("audit"));
        } else {
            sql = SqlStores.open(SqlConfig.sqliteFile(tmp.resolve("audit.db")), null);
            store = sql.audit();
        }
        return store;
    }

    private static AuditRecord rec(String id, String at, String actor, String action, String target) {
        return new AuditRecord(id, Instant.parse(at), actor, action, target, "detail of " + id, "node-1", "chat-" + id);
    }

    /** Ten records over three days, oldest first. */
    private static List<AuditRecord> sample() {
        List<AuditRecord> out = new ArrayList<>();
        out.add(rec("r01", "2026-01-01T08:00:00Z", "admin", "role.save", "dev"));
        out.add(rec("r02", "2026-01-01T09:00:00Z", "bob", "auth.signin", "bob"));
        out.add(rec("r03", "2026-01-01T23:59:59.999Z", "bob", "tool.call", "bash"));
        out.add(rec("r04", "2026-01-02T00:00:00Z", "bob", "tool.call", "read_file"));
        out.add(rec("r05", "2026-01-02T10:00:00Z", "ann", "auth.signin", "ann"));
        out.add(rec("r06", "2026-01-02T11:00:00Z", "ann", "auth_x.other", "ann"));
        out.add(rec("r07", "2026-01-02T12:00:00Z", "admin", "approval.granted", "bash"));
        out.add(rec("r08", "2026-01-03T01:00:00Z", "bob", "auth.signout", "bob"));
        out.add(rec("r09", "2026-01-03T02:00:00Z", null, "run.start", "main"));
        out.add(rec("r10", "2026-01-03T03:00:00Z", "system", "sandbox.stop", "c-1"));
        return out;
    }

    private static List<String> ids(List<AuditRecord> rs) {
        return rs.stream().map(AuditRecord::id).toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void emptyStore(String kind) {
        AuditStore s = open(kind);
        assertEquals(List.of(), s.query(AuditQuery.all(10)));
        assertTrue(s.verify().ok());
        assertEquals(0, s.verify().checked());
        assertEquals(0, s.purgeBefore(Instant.parse("2030-01-01T00:00:00Z")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void queryNewestFirstWithFiltersAndPaging(String kind) {
        AuditStore s = open(kind);
        List<AuditRecord> all = sample();
        s.append(all.subList(0, 4));
        s.append(all.subList(4, 10));
        assertEquals(0, s.failures());

        List<AuditRecord> got = s.query(AuditQuery.all(100));
        assertEquals(List.of("r10", "r09", "r08", "r07", "r06", "r05", "r04", "r03", "r02", "r01"), ids(got));
        assertEquals(all.get(0), got.get(9), "every field comes back as written");
        assertNull(got.get(1).actor());

        assertEquals(List.of("r08", "r04", "r03", "r02"),
                ids(s.query(new AuditQuery(null, null, "bob", null, null, 0, 100))));
        assertEquals(List.of("r08", "r05", "r02"),
                ids(s.query(new AuditQuery(null, null, null, "auth.", null, 0, 100))), "'.' and '_' are literal");
        assertEquals(List.of("r06"), ids(s.query(new AuditQuery(null, null, null, "auth_", null, 0, 100))));
        assertEquals(List.of("r07", "r03"), ids(s.query(new AuditQuery(null, null, null, null, "bash", 0, 100))));
        assertEquals(List.of("r05", "r04", "r03"), ids(s.query(new AuditQuery(Instant.parse("2026-01-01T23:59:59.999Z"),
                Instant.parse("2026-01-02T11:00:00Z"), null, null, null, 0, 100))), "from inclusive, to exclusive");

        assertEquals(List.of("r10", "r09", "r08"), ids(s.query(AuditQuery.all(3))));
        assertEquals(List.of("r07", "r06", "r05"), ids(s.query(AuditQuery.all(3).page(3, 3))));
        assertEquals(List.of("r01"), ids(s.query(AuditQuery.all(3).page(9, 3))));
        assertEquals(List.of(), ids(s.query(AuditQuery.all(3).page(10, 3))));

        AuditVerification v = s.verify();
        assertTrue(v.ok(), v.toString());
        assertEquals(10, v.checked());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void chainContinuesAfterReopen(String kind) {
        List<AuditRecord> all = sample();
        open(kind).append(all.subList(0, 5));
        AuditStore s = open(kind);
        s.append(all.subList(5, 10));
        assertEquals(10, s.query(AuditQuery.all(100)).size());
        AuditVerification v = s.verify();
        assertTrue(v.ok(), v.toString());
        assertEquals(10, v.checked());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void changedRecordBreaksTheChain(String kind) throws IOException {
        AuditStore s = open(kind);
        s.append(sample());
        if (kind.equals("file")) {
            Path f = tmp.resolve("audit").resolve("audit-2026-01-02.jsonl");
            String text = Files.readString(f, StandardCharsets.UTF_8);
            assertTrue(text.contains("detail of r05"));
            Files.writeString(f, text.replace("detail of r05", "detail of rXX"), StandardCharsets.UTF_8);
        } else {
            sql.database().run(tx -> tx.update("UPDATE audit_events SET detail = 'changed' WHERE id = 'r05'"));
        }
        AuditVerification v = s.verify();
        assertFalse(v.ok());
        assertNotNull(v.brokenAt());
        assertTrue(v.checked() >= 4 && v.checked() <= 5, v.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void removedRecordBreaksTheChain(String kind) throws IOException {
        AuditStore s = open(kind);
        s.append(sample());
        if (kind.equals("file")) {
            Path f = tmp.resolve("audit").resolve("audit-2026-01-02.jsonl");
            List<String> lines = new ArrayList<>(Files.readAllLines(f, StandardCharsets.UTF_8));
            lines.removeIf(l -> l.contains("\"r05\""));
            Files.writeString(f, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        } else {
            sql.database().run(tx -> tx.update("DELETE FROM audit_events WHERE id = 'r05'"));
        }
        AuditVerification v = s.verify();
        assertFalse(v.ok());
        assertTrue(v.brokenAt().contains("r06"), v.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void retentionRemovesOldRecordsAndTheRestStillVerifies(String kind) {
        AuditStore s = open(kind);
        s.append(sample());
        int removed = s.purgeBefore(Instant.parse("2026-01-02T12:00:00Z"));
        List<String> left = ids(s.query(AuditQuery.all(100)));
        if (kind.equals("file")) { // whole files: 2026-01-02 still holds a newer record and stays
            assertEquals(3, removed);
            assertEquals(List.of("r10", "r09", "r08", "r07", "r06", "r05", "r04"), left);
            assertFalse(Files.exists(tmp.resolve("audit").resolve("audit-2026-01-01.jsonl")));
        } else {
            assertEquals(6, removed);
            assertEquals(List.of("r10", "r09", "r08", "r07"), left);
        }
        AuditVerification v = s.verify();
        assertTrue(v.ok(), v.toString());
        assertEquals(left.size(), v.checked());

        s.append(List.of(rec("r11", "2026-01-04T00:00:00Z", "bob", "auth.signin", "bob")));
        assertTrue(s.verify().ok());
        // everything is old: the newest file / row stays as the chain anchor
        s.purgeBefore(Instant.parse("2026-02-01T00:00:00Z"));
        assertEquals(List.of("r11"), kind.equals("file") ? ids(s.query(AuditQuery.all(10)))
                : ids(s.query(AuditQuery.all(10))));
        assertTrue(s.verify().ok());
    }

    @Test
    void fileRecordJustBeforeMidnightWrittenLaterStaysInChainOrder() {
        AuditStore s = open("file");
        s.append(List.of(rec("a", "2026-01-02T00:00:01Z", "bob", "x", null)));
        s.append(List.of(rec("b", "2026-01-01T23:59:59Z", "bob", "x", null))); // late: goes to the newest file
        assertFalse(Files.exists(tmp.resolve("audit").resolve("audit-2026-01-01.jsonl")));
        assertTrue(s.verify().ok());
        assertEquals(2, s.verify().checked());
    }

    @Test
    void fileLinesEndWithLineFeedOnEverySystem() throws IOException {
        AuditStore s = open("file");
        s.append(sample().subList(0, 2));
        byte[] b = Files.readAllBytes(tmp.resolve("audit").resolve("audit-2026-01-01.jsonl"));
        String text = new String(b, StandardCharsets.UTF_8);
        assertFalse(text.contains("\r"));
        assertEquals(2, text.split("\n", -1).length - 1);
    }

    @Test
    void sqlMigrationCreatesTheAuditTable() {
        open("sql");
        sql.database().run(tx -> {
            tx.update("DROP TABLE audit_events");
            tx.update("DELETE FROM schema_version");
            tx.update("INSERT INTO schema_version (version) VALUES (13)");
        });
        AuditStore s = open("sql");
        assertEquals(Schema.VERSION, Schema.version(sql.database()));
        s.append(sample());
        assertTrue(s.verify().ok());
    }

    @Test
    void fileCrashTornTailIsRepairedOnReopen() throws IOException {
        open("file").append(sample());
        Path f = tmp.resolve("audit").resolve("audit-2026-01-03.jsonl");
        Files.write(f, "{\"id\":\"cut".getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
        AuditStore s = open("file");
        assertTrue(s.verify().ok(), s.verify().toString());
        assertEquals(10, s.verify().checked());
        assertEquals("{\"id\":\"cut", Files.readString(
                tmp.resolve("audit").resolve("audit-2026-01-03.jsonl.partial"), StandardCharsets.UTF_8));
        s.append(List.of(rec("r11", "2026-01-03T04:00:00Z", "bob", "x", null)));
        assertTrue(s.verify().ok(), s.verify().toString());
        assertEquals(11, s.verify().checked());
    }

    @Test
    void fileFailedAppendIsRepairedBeforeTheNextAppend() throws IOException {
        AuditStore s = open("file");
        s.append(sample().subList(0, 3));
        assertThrows(AuditWriteException.class, () -> s.append(java.util.Arrays.asList(
                rec("r04", "2026-01-01T23:00:00Z", "bob", "x", null), null))); // fails midway
        assertEquals(2, s.failures());
        Files.write(tmp.resolve("audit").resolve("audit-2026-01-01.jsonl"), "{\"half".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        s.append(List.of(rec("r05", "2026-01-01T23:30:00Z", "bob", "x", null)));
        AuditVerification v = s.verify();
        assertTrue(v.ok(), v.toString());
        assertEquals(5, v.checked()); // r04 was written whole before the failure
    }

    @Test
    void fileCorruptMiddleLineIsStillReported() throws IOException {
        AuditStore s = open("file");
        s.append(sample());
        Path f = tmp.resolve("audit").resolve("audit-2026-01-02.jsonl");
        Files.writeString(f, Files.readString(f, StandardCharsets.UTF_8).replaceFirst("\\{\"[^\n]*\"r05\"[^\n]*\n", "garbage\n"),
                StandardCharsets.UTF_8);
        AuditStore reopened = open("file");
        assertFalse(reopened.verify().ok());
    }

    @Test
    void filePurgeKeepsTheNewestFile() {
        AuditStore s = open("file");
        s.append(sample().subList(0, 4));
        s.purgeBefore(Instant.parse("2030-01-01T00:00:00Z"));
        assertTrue(Files.exists(tmp.resolve("audit").resolve("audit-2026-01-02.jsonl")));
        assertFalse(Files.exists(tmp.resolve("audit").resolve("audit-2026-01-01.jsonl")));
        assertTrue(s.verify().ok());
    }

    @Test
    void sqlPurgeIsAPrefixBySeqDespiteClockSkew() {
        AuditStore s = open("sql");
        s.append(List.of(rec("a", "2026-01-05T00:00:00Z", "bob", "x", null),
                rec("b", "2026-01-01T00:00:00Z", "bob", "x", null), // skewed node: older than the cutoff, mid-chain
                rec("c", "2026-01-06T00:00:00Z", "bob", "x", null)));
        assertEquals(0, s.purgeBefore(Instant.parse("2026-01-03T00:00:00Z")));
        assertEquals(3, s.query(AuditQuery.all(10)).size());
        assertTrue(s.verify().ok(), s.verify().toString());
    }

    @Test
    void sqlReadAfterIsAscendingBySeqAndPaged() {
        SqlAuditStore s = (SqlAuditStore) open("sql");
        assertEquals(0, s.lastSeq());
        assertEquals(List.of(), s.readAfter(0, 10));
        s.append(sample().subList(0, 4));
        s.append(sample().subList(4, 10));
        assertEquals(10, s.lastSeq());
        List<SequencedAuditStore.SequencedRecord> first = s.readAfter(0, 4);
        assertEquals(List.of(1L, 2L, 3L, 4L), first.stream().map(SequencedAuditStore.SequencedRecord::seq).toList());
        assertEquals(sample().get(0), first.get(0).record());
        assertEquals(List.of("r05", "r06", "r07", "r08", "r09", "r10"),
                ids(s.readAfter(4, 100).stream().map(SequencedAuditStore.SequencedRecord::record).toList()));
        assertEquals(List.of(), s.readAfter(10, 10));
        assertThrows(IllegalArgumentException.class, () -> s.readAfter(0, 0));
    }

    @Test
    void sqlCursorIsCreatedOnceAndMovesByCompareAndSet() {
        SqlAuditStore s = (SqlAuditStore) open("sql");
        assertTrue(s.cursor("splunk").isEmpty());
        assertFalse(s.advanceCursor("splunk", 0, 5), "no cursor, nothing moves");
        s.initCursor("splunk", 3);
        s.initCursor("splunk", 9); // exists: stays at 3
        assertEquals(3, s.cursor("splunk").orElseThrow().seq());
        assertFalse(s.advanceCursor("splunk", 2, 5), "another server moved it");
        assertTrue(s.advanceCursor("splunk", 3, 5));
        assertFalse(s.advanceCursor("splunk", 3, 7), "a stale expected value loses");
        assertEquals(5, s.cursor("splunk").orElseThrow().seq());
        s.initCursor("elastic", 0);
        assertEquals(List.of("elastic", "splunk"), s.cursors().stream().map(SequencedAuditStore.Cursor::sink).toList());
        assertTrue(s.cursors().get(1).updatedAt().isAfter(Instant.now().minusSeconds(60)));
    }

    @Test
    void sqlPurgeNeverRemovesWhatACursorHasNotDelivered() {
        SqlAuditStore s = (SqlAuditStore) open("sql");
        s.append(sample());
        s.initCursor("siem", 3); // r01..r03 delivered
        assertEquals(3, s.purgeBefore(Instant.parse("2030-01-01T00:00:00Z")));
        assertEquals(List.of("r10", "r09", "r08", "r07", "r06", "r05", "r04"), ids(s.query(AuditQuery.all(100))));
        assertEquals(0, s.purgeBefore(Instant.parse("2030-01-01T00:00:00Z")), "held by the cursor");
        assertTrue(s.advanceCursor("siem", 3, 10));
        assertEquals(6, s.purgeBefore(Instant.parse("2030-01-01T00:00:00Z")), "all delivered: the anchor rule again");
        assertEquals(List.of("r10"), ids(s.query(AuditQuery.all(10))));
        assertTrue(s.verify().ok());
        // a cursor ahead of the cutoff does not widen the purge
        s.append(List.of(rec("r11", "2031-01-01T00:00:00Z", "bob", "x", null)));
        assertTrue(s.advanceCursor("siem", 10, 11));
        assertEquals(0, s.purgeBefore(Instant.parse("2020-01-01T00:00:00Z")));
    }

    @Test
    void sqlMigrationCreatesTheForwardTable() {
        open("sql");
        sql.database().run(tx -> {
            tx.update("DROP TABLE audit_forward");
            tx.update("DELETE FROM schema_version");
            tx.update("INSERT INTO schema_version (version) VALUES (14)");
        });
        SqlAuditStore s = (SqlAuditStore) open("sql");
        assertEquals(Schema.VERSION, Schema.version(sql.database()));
        s.initCursor("siem", 0);
        assertEquals(0, s.cursor("siem").orElseThrow().seq());
    }

    @Test
    void sqlFullPurgeKeepsOneAnchorAndChainContinues() {
        AuditStore s = open("sql");
        s.append(sample());
        assertEquals(9, s.purgeBefore(Instant.parse("2030-01-01T00:00:00Z")));
        assertEquals(List.of("r10"), ids(s.query(AuditQuery.all(10))));
        s.append(List.of(rec("r11", "2026-01-04T00:00:00Z", "bob", "x", null)));
        AuditVerification v = s.verify();
        assertTrue(v.ok(), v.toString());
        assertEquals(2, v.checked());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void headIsTheNewestRecord(String kind) {
        AuditStore s = open(kind);
        assertTrue(s.head().isEmpty());
        List<AuditRecord> all = sample();
        s.append(all.subList(0, 4));
        AuditHead h = s.head().orElseThrow();
        assertEquals("r04", h.id());
        assertEquals(4, h.seq());
        assertEquals("tool.call", h.action());
        s.append(all.subList(4, 10));
        AuditStore reopened = open(kind);
        h = reopened.head().orElseThrow();
        assertEquals("r10", h.id());
        assertEquals(10, h.seq());
        assertFalse(h.anchor());
        reopened.purgeBefore(Instant.parse("2026-01-02T12:00:00Z"));
        assertEquals("r10", reopened.head().orElseThrow().id(), "retention keeps the head");
    }

    /** The anchor record the audit plugin writes for the head of the store. */
    private static AuditRecord anchorOf(AuditStore s, String id, String at) {
        AuditHead h = s.head().orElseThrow();
        return new AuditRecord(id, Instant.parse(at), "system", AuditHead.ANCHOR, h.id(), h.anchorDetail(), "node-1", null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void verifyReportsTheLastAnchor(String kind) {
        AuditStore s = open(kind);
        s.append(sample().subList(0, 5));
        assertNull(s.verify().lastAnchor());
        s.append(List.of(anchorOf(s, "a1", "2026-01-02T10:30:00Z")));
        s.append(sample().subList(5, 10));
        AuditHead named = s.head().orElseThrow();
        s.append(List.of(anchorOf(s, "a2", "2026-01-03T03:30:00Z")));
        AuditVerification v = s.verify();
        assertTrue(v.ok(), v.toString());
        assertEquals(12, v.checked());
        assertEquals(named.id(), v.lastAnchor().id());
        assertEquals(named.hash(), v.lastAnchor().hash());
    }

    /** Rewrites the whole chain from the oldest record, as someone with write access could: changes and new hashes. */
    private void rewrite(String kind, java.util.function.UnaryOperator<AuditRecord> change) throws IOException {
        if (kind.equals("file")) {
            String prev = null;
            List<Path> files;
            try (var list = Files.list(tmp.resolve("audit"))) {
                files = list.filter(p -> p.getFileName().toString().endsWith(".jsonl")).sorted().toList();
            }
            for (Path f : files) {
                StringBuilder out = new StringBuilder();
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    if (line.isEmpty()) continue;
                    String l = AuditChain.line(change.apply(AuditChain.parse(line).record()), prev);
                    out.append(l).append('\n');
                    prev = AuditChain.hash(l);
                }
                Files.writeString(f, out.toString(), StandardCharsets.UTF_8);
            }
        } else {
            sql.database().run(tx -> {
                String prev = null;
                for (AuditRecord r : tx.query("SELECT id, at, actor, action, target, detail, node, chat_id FROM "
                        + "audit_events ORDER BY seq", rs -> new AuditRecord(rs.getString("id"),
                        Instant.ofEpochMilli(rs.getLong("at")), rs.getString("actor"), rs.getString("action"),
                        rs.getString("target"), rs.getString("detail"), rs.getString("node"), rs.getString("chat_id")))) {
                    AuditRecord c = change.apply(r);
                    String hash = AuditChain.hash(c, prev);
                    tx.update("UPDATE audit_events SET detail = ?, prev_hash = ?, hash = ? WHERE id = ?", c.detail(),
                            prev, hash, c.id());
                    prev = hash;
                }
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void rewrittenChainBeforeAnAnchorIsDetected(String kind) throws IOException {
        AuditStore s = open(kind);
        s.append(sample());
        s.append(List.of(anchorOf(s, "a1", "2026-01-03T03:30:00Z")));
        s.append(List.of(rec("r11", "2026-01-03T04:00:00Z", "bob", "x", null)));
        assertTrue(s.verify().ok());

        rewrite(kind, r -> r); // same content: the same hashes
        assertTrue(s.verify().ok(), s.verify().toString());

        rewrite(kind, r -> r.id().equals("r05") ? new AuditRecord(r.id(), r.at(), r.actor(), r.action(), r.target(),
                "changed", r.node(), r.chatId()) : r);
        AuditVerification v = open(kind).verify();
        assertFalse(v.ok(), "every link holds, the anchor does not");
        assertTrue(v.brokenAt().contains("r10"), v.toString());
        assertTrue(v.message().contains("anchor"), v.message());
    }

    @Test
    void sqlAppendFailureThrowsAndIsCounted() {
        AuditStore s = open("sql");
        s.append(sample().subList(0, 2));
        sql.database().run(tx -> tx.update("DROP TABLE audit_events"));
        AuditWriteException e = assertThrows(AuditWriteException.class, () -> s.append(sample().subList(2, 5)));
        assertTrue(e.getMessage().contains("3 records"), e.getMessage());
        assertEquals(3, s.failures());
    }
}
