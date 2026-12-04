package org.kendar.llm.web.sql;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kendar.llm.audit.FileAuditStore;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;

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
        s.append(java.util.Arrays.asList(rec("r04", "2026-01-01T23:00:00Z", "bob", "x", null), null)); // fails midway
        assertTrue(s.failures() > 0);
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
}
