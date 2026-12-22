package org.kendar.llm.audit.siem;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.SequencedAuditStore;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlStores;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** The forwarder on a real SQL audit store (a SQLite file): the table is the outbox, the cursor a row of it. */
class ForwardingAuditStoreTest {

    @TempDir
    Path tmp;

    private final List<SqlStores> opened = new ArrayList<>();
    private final List<ForwardingAuditStore> forwarders = new ArrayList<>();

    @AfterEach
    void close() {
        forwarders.forEach(ForwardingAuditStore::stop);
        opened.forEach(SqlStores::close);
    }

    static class SinkFake implements SiemSink {
        final List<String> sent = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger calls = new AtomicInteger();
        volatile int failFirst;
        volatile boolean closed;

        @Override
        public void send(List<AuditRecord> batch) throws IOException {
            if (calls.incrementAndGet() <= failFirst) throw new IOException("down");
            batch.forEach(r -> sent.add(r.id()));
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** A store on the test database; each call is another connection pool, as another server would have. */
    private SequencedAuditStore store() {
        SqlStores s = SqlStores.open(SqlConfig.sqliteFile(tmp.resolve("audit.db")), null);
        opened.add(s);
        return s.audit();
    }

    private ForwardingAuditStore forwarder(SequencedAuditStore store, SiemSink sink, ForwardingAuditStore.Options o) {
        ForwardingAuditStore f = new ForwardingAuditStore(store, "siem", sink, o);
        forwarders.add(f);
        return f;
    }

    private static ForwardingAuditStore.Options opts(int batch, ForwardingAuditStore.Start start) {
        return new ForwardingAuditStore.Options(batch, 1, 20, start);
    }

    private static AuditRecord rec(String id) {
        return new AuditRecord(id, Instant.now(), "u", "act", null, null, null, null);
    }

    private static List<AuditRecord> recs(String prefix, int n) {
        List<AuditRecord> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(rec(prefix + i));
        return out;
    }

    private static void await(BooleanSupplier c) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!c.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "timeout");
            Thread.sleep(5);
        }
    }

    private static long cursor(SequencedAuditStore s) {
        return s.cursor("siem").orElseThrow().seq();
    }

    @Test
    void writesTheStoreThenShipsInOrderAndMovesTheCursor() throws Exception {
        SequencedAuditStore store = store();
        SinkFake sink = new SinkFake();
        ForwardingAuditStore f = forwarder(store, sink, opts(10, ForwardingAuditStore.Start.TAIL));
        f.append(List.of(rec("a"), rec("b")));
        assertEquals(2, store.query(AuditQuery.all(10)).size());
        await(() -> f.forwarded() == 2);
        assertEquals(List.of("a", "b"), sink.sent);
        assertEquals(store.lastSeq(), cursor(store));
        assertEquals(0, f.pending());
        assertEquals(0, f.failures());
        assertEquals(2, f.query(AuditQuery.all(10)).size());
        assertTrue(f.verify().ok());
    }

    @Test
    void tailSkipsWhatTheStoreHeldBeginningShipsIt() throws Exception {
        SequencedAuditStore store = store();
        store.append(List.of(rec("old1"), rec("old2")));
        SinkFake tail = new SinkFake();
        ForwardingAuditStore t = new ForwardingAuditStore(store, "tail", tail, opts(10, ForwardingAuditStore.Start.TAIL));
        forwarders.add(t);
        SinkFake all = new SinkFake();
        ForwardingAuditStore b = new ForwardingAuditStore(store, "all", all,
                opts(10, ForwardingAuditStore.Start.BEGINNING));
        forwarders.add(b);
        t.append(List.of(rec("new")));
        await(() -> t.forwarded() == 1 && b.forwarded() == 3);
        assertEquals(List.of("new"), tail.sent);
        assertEquals(List.of("old1", "old2", "new"), all.sent);
        assertEquals(List.of("all", "tail"), store.cursors().stream().map(SequencedAuditStore.Cursor::sink).toList());
    }

    @Test
    void aFailedSendIsRetriedUntilItGoesThroughNothingIsDropped() throws Exception {
        SequencedAuditStore store = store();
        SinkFake sink = new SinkFake();
        sink.failFirst = 8; // more than any former attempt limit
        ForwardingAuditStore f = forwarder(store, sink, opts(10, ForwardingAuditStore.Start.TAIL));
        f.append(List.of(rec("a"), rec("b")));
        await(() -> f.forwarded() == 2);
        assertEquals(List.of("a", "b"), sink.sent);
        assertEquals(8, f.sendFailures());
        assertEquals(9, sink.calls.get());
    }

    @Test
    void aNewForwarderResumesFromTheCursorAfterARestart() throws Exception {
        SequencedAuditStore store = store();
        SinkFake first = new SinkFake();
        ForwardingAuditStore f1 = forwarder(store, first, opts(10, ForwardingAuditStore.Start.TAIL));
        f1.append(List.of(rec("a"), rec("b")));
        await(() -> f1.forwarded() == 2);
        SinkFake down = new SinkFake();
        down.failFirst = Integer.MAX_VALUE;
        f1.stop();
        ForwardingAuditStore f2 = forwarder(store, down, opts(10, ForwardingAuditStore.Start.TAIL));
        f2.append(List.of(rec("c"), rec("d")));
        await(() -> f2.sendFailures() > 0);
        f2.stop(); // the SIEM never took c and d: they stay in the table
        assertEquals(2, f2.pending());
        store.append(List.of(rec("e"))); // written while no forwarder runs

        SinkFake back = new SinkFake();
        ForwardingAuditStore f3 = forwarder(store(), back, opts(10, ForwardingAuditStore.Start.TAIL));
        await(() -> f3.forwarded() == 3);
        assertEquals(List.of("c", "d", "e"), back.sent, "the existing cursor wins over start=tail");
        assertEquals(List.of("a", "b"), first.sent);
        assertTrue(first.closed && down.closed);
    }

    @Test
    void twoServersOnOneDatabaseLoseNothing() throws Exception {
        SequencedAuditStore s1 = store();
        SequencedAuditStore s2 = store();
        SinkFake k1 = new SinkFake();
        SinkFake k2 = new SinkFake();
        ForwardingAuditStore f1 = forwarder(s1, k1, opts(7, ForwardingAuditStore.Start.TAIL));
        ForwardingAuditStore f2 = forwarder(s2, k2, opts(7, ForwardingAuditStore.Start.TAIL));
        Thread w1 = new Thread(() -> {
            for (int i = 0; i < 40; i++) f1.append(List.of(rec("x" + i), rec("y" + i)));
        });
        Thread w2 = new Thread(() -> {
            for (int i = 0; i < 40; i++) f2.append(List.of(rec("z" + i)));
        });
        w1.start();
        w2.start();
        w1.join();
        w2.join();
        assertEquals(0, s1.failures() + s2.failures());
        assertEquals(120, s1.lastSeq());
        await(() -> cursor(s1) == 120);
        Set<String> all = new HashSet<>(k1.sent);
        all.addAll(k2.sent);
        assertEquals(120, all.size(), "every record reached the SIEM at least once");
        assertEquals(120, f1.forwarded() + f2.forwarded(), "each record moved the cursor once");
        assertEquals(0, f1.pending());
        assertTrue(s1.verify().ok());
    }

    @Test
    void stopShipsWhatIsPendingThenCloseClosesSinkAndStore() {
        SequencedAuditStore store = store();
        SinkFake sink = new SinkFake();
        ForwardingAuditStore f = new ForwardingAuditStore(store, "siem", sink,
                new ForwardingAuditStore.Options(2, 1, 60_000, ForwardingAuditStore.Start.TAIL));
        store.append(recs("r", 7)); // not through the forwarder: nothing wakes it before the stop
        f.close();
        assertEquals(7, sink.sent.size());
        assertEquals(7, f.forwarded());
        assertTrue(sink.closed);
    }

    @Test
    void invalidOptionsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new ForwardingAuditStore.Options(0, 1, 1, ForwardingAuditStore.Start.TAIL));
        assertThrows(IllegalArgumentException.class,
                () -> new ForwardingAuditStore.Options(1, 1, 0, ForwardingAuditStore.Start.TAIL));
        assertThrows(NullPointerException.class, () -> new ForwardingAuditStore.Options(1, 1, 1, null));
    }
}
