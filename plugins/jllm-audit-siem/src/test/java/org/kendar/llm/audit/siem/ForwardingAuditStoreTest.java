package org.kendar.llm.audit.siem;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class ForwardingAuditStoreTest {

    static final class MemStore implements AuditStore {
        final List<AuditRecord> records = Collections.synchronizedList(new ArrayList<>());
        volatile boolean closed;
        volatile int shippedAtAppend = -1;
        SinkFake sink;

        @Override
        public void append(List<AuditRecord> r) {
            records.addAll(r);
            if (sink != null) shippedAtAppend = sink.sent.size();
        }

        @Override
        public List<AuditRecord> query(AuditQuery q) {
            return List.copyOf(records);
        }

        @Override
        public int purgeBefore(Instant c) {
            return 0;
        }

        @Override
        public AuditVerification verify() {
            return null;
        }

        @Override
        public long failures() {
            return 7;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    static class SinkFake implements SiemSink {
        final List<String> sent = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger calls = new AtomicInteger();
        volatile int failFirst;
        volatile CountDownLatch gate;
        final CountDownLatch entered = new CountDownLatch(1);
        volatile boolean closed;

        @Override
        public void send(List<AuditRecord> batch) throws IOException {
            entered.countDown();
            if (gate != null) {
                try {
                    gate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
            if (calls.incrementAndGet() <= failFirst) throw new IOException("down");
            batch.forEach(r -> sent.add(r.id()));
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static AuditRecord rec(String id) {
        return new AuditRecord(id, Instant.now(), "u", "act", null, null, null, null);
    }

    private static void await(BooleanSupplier c) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!c.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "timeout");
            Thread.sleep(5);
        }
    }

    private static ForwardingAuditStore.Options opts(int cap, int batch, int attempts, boolean block) {
        return new ForwardingAuditStore.Options(cap, batch, attempts, 1, block);
    }

    @Test
    void writesDelegateFirstThenShips() throws Exception {
        MemStore store = new MemStore();
        SinkFake sink = new SinkFake();
        store.sink = sink;
        sink.gate = new CountDownLatch(1);
        ForwardingAuditStore f = new ForwardingAuditStore(store, sink, opts(100, 10, 3, false));
        f.append(List.of(rec("a"), rec("b")));
        assertEquals(2, store.records.size());
        assertEquals(0, store.shippedAtAppend, "delegate must be written before anything is shipped");
        sink.gate.countDown();
        await(() -> f.forwarded() == 2);
        assertEquals(List.of("a", "b"), sink.sent);
        assertEquals(7, f.failures());
        assertEquals(2, f.query(null).size());
        f.close();
    }

    @Test
    void retriesThenSucceeds() throws Exception {
        SinkFake sink = new SinkFake();
        sink.failFirst = 2;
        ForwardingAuditStore f = new ForwardingAuditStore(new MemStore(), sink, opts(100, 10, 5, false));
        f.append(List.of(rec("a")));
        await(() -> f.forwarded() == 1);
        assertEquals(3, sink.calls.get());
        assertEquals(0, f.forwardFailures());
        f.close();
    }

    @Test
    void givesUpAfterMaxAttempts() throws Exception {
        SinkFake sink = new SinkFake();
        sink.failFirst = Integer.MAX_VALUE;
        ForwardingAuditStore f = new ForwardingAuditStore(new MemStore(), sink, opts(100, 10, 3, false));
        f.append(List.of(rec("a"), rec("b")));
        await(() -> f.forwardFailures() == 2);
        assertEquals(3, sink.calls.get());
        assertEquals(0, f.forwarded());
        assertTrue(sink.sent.isEmpty());
        f.close();
    }

    @Test
    void dropsWhenQueueFull() throws Exception {
        SinkFake sink = new SinkFake();
        sink.gate = new CountDownLatch(1);
        ForwardingAuditStore f = new ForwardingAuditStore(new MemStore(), sink, opts(2, 1, 3, false));
        f.append(List.of(rec("a")));
        assertTrue(sink.entered.await(5, TimeUnit.SECONDS)); // shipper holds "a", queue is empty
        f.append(List.of(rec("b"), rec("c"), rec("d"), rec("e")));
        assertEquals(2, f.dropped());
        sink.gate.countDown();
        await(() -> f.forwarded() == 3);
        assertEquals(List.of("a", "b", "c"), sink.sent);
        f.close();
    }

    @Test
    void deduplicatesReappendedId() throws Exception {
        MemStore store = new MemStore();
        SinkFake sink = new SinkFake();
        ForwardingAuditStore f = new ForwardingAuditStore(store, sink, opts(100, 10, 3, false));
        f.append(List.of(rec("a")));
        f.append(List.of(rec("a"), rec("b")));
        assertEquals(1, f.duplicates());
        f.close();
        assertEquals(List.of("a", "b"), sink.sent);
        assertEquals(3, store.records.size(), "the delegate still receives every append");
    }

    @Test
    void closeFlushesQueueAndClosesSinkAndStore() {
        MemStore store = new MemStore();
        SinkFake sink = new SinkFake();
        ForwardingAuditStore f = new ForwardingAuditStore(store, sink, opts(100, 2, 3, false));
        for (int i = 0; i < 7; i++) f.append(List.of(rec("r" + i)));
        f.close();
        assertEquals(7, sink.sent.size());
        assertEquals(7, f.forwarded());
        assertTrue(sink.closed);
        assertTrue(store.closed);
    }

    @Test
    void invalidOptionsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ForwardingAuditStore.Options(0, 1, 1, 0, false));
    }
}
