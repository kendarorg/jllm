package org.kendar.llm.cluster;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What every cluster backend must do, the same for the in-memory and the Redis implementation. Keys are prefixed per
 * test, so a shared backend needs no cleaning. Times to live are short; {@link #advance} moves time past them (a
 * clock for memory, a sleep for a real server).
 */
public abstract class ClusterContractTest {

    /** A short time to live, and a wait that is surely past it. */
    protected static final Duration SHORT = Duration.ofMillis(500);
    protected static final Duration PAST_SHORT = Duration.ofMillis(900);

    /** A cluster on the backend under test; every call with the same backend shares its state, whatever the node id. */
    protected abstract Cluster cluster(String nodeId);

    /** Moves time forward by {@code d} for the backend. */
    protected abstract void advance(Duration d);

    protected String p;

    @BeforeEach
    void prefix() {
        p = "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + ":";
    }

    protected static void await(BooleanSupplier condition, String what) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("Not seen in 5 s: " + what);
    }

    // ---- expiring store

    @Test
    void expiringPutGetTakeRemove() {
        ExpiringStore s = cluster("a").expiring();
        s.put(p + "k", "v1", Duration.ofMinutes(1));
        assertEquals(Optional.of("v1"), s.get(p + "k"));
        s.put(p + "k", "v2", Duration.ofMinutes(1));
        assertEquals(Optional.of("v2"), s.get(p + "k"));
        assertEquals(Optional.of("v2"), s.take(p + "k"));
        assertEquals(Optional.empty(), s.take(p + "k"), "single use");
        assertEquals(Optional.empty(), s.get(p + "missing"));
        s.put(p + "r", "x", Duration.ofMinutes(1));
        assertTrue(s.remove(p + "r"));
        assertFalse(s.remove(p + "r"));
    }

    @Test
    void expiringPutIfAbsentAndTtl() {
        ExpiringStore s = cluster("a").expiring();
        assertTrue(s.putIfAbsent(p + "k", "first", Duration.ofMinutes(1)));
        assertFalse(s.putIfAbsent(p + "k", "second", Duration.ofMinutes(1)));
        assertEquals(Optional.of("first"), s.get(p + "k"));
        Duration left = s.ttl(p + "k").orElseThrow();
        assertTrue(left.compareTo(Duration.ofSeconds(50)) > 0 && left.compareTo(Duration.ofMinutes(1)) <= 0, left.toString());
        assertEquals(Optional.empty(), s.ttl(p + "missing"));
    }

    @Test
    void expiringKeysGoAway() {
        ExpiringStore s = cluster("a").expiring();
        s.put(p + "k", "v", SHORT);
        assertTrue(s.get(p + "k").isPresent());
        advance(PAST_SHORT);
        assertEquals(Optional.empty(), s.get(p + "k"));
        assertEquals(Optional.empty(), s.take(p + "k"));
        assertTrue(s.putIfAbsent(p + "k", "again", Duration.ofMinutes(1)), "an expired key is absent");
    }

    @Test
    void expiringKeysAndRemovePrefix() {
        ExpiringStore s = cluster("a").expiring();
        s.put(p + "u:1", "a", Duration.ofMinutes(1));
        s.put(p + "u:2", "b", Duration.ofMinutes(1));
        s.put(p + "v:1", "c", Duration.ofMinutes(1));
        s.put(p + "u*?[x]", "glob characters are literal", Duration.ofMinutes(1));
        List<String> keys = new ArrayList<>(s.keys(p + "u:", 100));
        keys.sort(null);
        assertEquals(List.of(p + "u:1", p + "u:2"), keys);
        assertEquals(List.of(p + "u*?[x]"), s.keys(p + "u*?[", 100));
        assertEquals(1, s.keys(p + "u:", 1).size());
        assertEquals(2, s.removePrefix(p + "u:"));
        assertTrue(s.keys(p + "u:", 100).isEmpty());
        assertTrue(s.get(p + "v:1").isPresent());
    }

    @Test
    void expiringTakeIsAtomic() throws Exception {
        ExpiringStore s = cluster("a").expiring();
        s.put(p + "once", "v", Duration.ofMinutes(1));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> got = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                got.add(pool.submit(() -> {
                    go.await();
                    return s.take(p + "once").isPresent();
                }));
            }
            go.countDown();
            int winners = 0;
            for (Future<Boolean> f : got) if (f.get(10, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- counters

    @Test
    void countersAddGetRemove() {
        SharedCounters c = cluster("a").counters();
        assertEquals(0, c.get(p + "n"));
        assertEquals(1, c.add(p + "n", 1, Duration.ofMinutes(1)));
        assertEquals(4, c.add(p + "n", 3, Duration.ofMinutes(1)));
        assertEquals(3, c.add(p + "n", -1, Duration.ofMinutes(1)));
        assertEquals(3, c.get(p + "n"));
        assertTrue(c.remove(p + "n"));
        assertEquals(0, c.get(p + "n"));
        assertFalse(c.remove(p + "n"));
    }

    @Test
    void counterWindowStartsWithTheFirstAdd() {
        SharedCounters c = cluster("a").counters();
        c.add(p + "n", 1, SHORT);
        advance(Duration.ofMillis(300));
        c.add(p + "n", 1, SHORT); // does not extend the window
        advance(Duration.ofMillis(600));
        assertEquals(0, c.get(p + "n"), "gone one ttl after the first add");
        assertEquals(1, c.add(p + "n", 1, Duration.ofMinutes(1)), "a new window starts at 0");
    }

    @Test
    void countersRemovePrefix() {
        SharedCounters c = cluster("a").counters();
        c.add(p + "u:1", 1, Duration.ofMinutes(1));
        c.add(p + "u:2", 1, Duration.ofMinutes(1));
        c.bucket(p + "u:b", SharedCounters.BucketOp.TAKE, 10, Duration.ofMinutes(1), 1);
        c.add(p + "v:1", 1, Duration.ofMinutes(1));
        assertEquals(3, c.removePrefix(p + "u:"));
        assertEquals(0, c.get(p + "u:1"));
        assertEquals(1, c.get(p + "v:1"));
        var b = c.bucket(p + "u:b", SharedCounters.BucketOp.PEEK, 10, Duration.ofMinutes(1), 0);
        assertEquals(10, b.tokens(), 0.01, "the bucket starts full again");
    }

    // ---- token bucket

    @Test
    void bucketTakesUntilEmptyThenRefuses() {
        SharedCounters c = cluster("a").counters();
        String k = p + "b";
        Duration hour = Duration.ofHours(1);
        for (int i = 0; i < 3; i++) assertTrue(c.bucket(k, SharedCounters.BucketOp.TAKE, 3, hour, 1).allowed());
        var r = c.bucket(k, SharedCounters.BucketOp.TAKE, 3, hour, 1);
        assertFalse(r.allowed());
        assertTrue(r.retryAfterSeconds() > 0 && r.retryAfterSeconds() <= 1200, "about a third of an hour: " + r);
        assertFalse(c.bucket(k, SharedCounters.BucketOp.PEEK, 3, hour, 1).allowed());
    }

    @Test
    void bucketPeekTakesNothing() {
        SharedCounters c = cluster("a").counters();
        String k = p + "b";
        Duration hour = Duration.ofHours(1);
        for (int i = 0; i < 5; i++) assertTrue(c.bucket(k, SharedCounters.BucketOp.PEEK, 2, hour, 2).allowed());
        assertEquals(2, c.bucket(k, SharedCounters.BucketOp.PEEK, 2, hour, 0).tokens(), 0.01);
    }

    @Test
    void bucketChargeGoesIntoDebtDownToOneCapacity() {
        SharedCounters c = cluster("a").counters();
        String k = p + "b";
        Duration hour = Duration.ofHours(1);
        var r = c.bucket(k, SharedCounters.BucketOp.CHARGE, 10, hour, 25);
        assertTrue(r.allowed());
        assertEquals(-10, r.tokens(), 0.01);
        assertFalse(c.bucket(k, SharedCounters.BucketOp.PEEK, 10, hour, 1).allowed());
    }

    @Test
    void bucketAmountOverCapacityNeverFits() {
        SharedCounters c = cluster("a").counters();
        var r = c.bucket(p + "b", SharedCounters.BucketOp.TAKE, 5, Duration.ofSeconds(60), 6);
        assertFalse(r.allowed());
        assertEquals(60, r.retryAfterSeconds());
    }

    @Test
    void bucketRaisedCapacityAppliesAtOnceLoweredClamps() {
        SharedCounters c = cluster("a").counters();
        String k = p + "b";
        Duration hour = Duration.ofHours(1);
        c.bucket(k, SharedCounters.BucketOp.TAKE, 2, hour, 2);
        assertFalse(c.bucket(k, SharedCounters.BucketOp.PEEK, 2, hour, 1).allowed());
        assertTrue(c.bucket(k, SharedCounters.BucketOp.TAKE, 5, hour, 3).allowed(), "raised by 3: 3 more tokens");
        c.bucket(k, SharedCounters.BucketOp.CHARGE, 100, hour, 0); // +95
        assertEquals(1, c.bucket(k, SharedCounters.BucketOp.PEEK, 1, hour, 0).tokens(), 0.01, "clamped to the capacity");
    }

    @Test
    void bucketRefillsOverTime() {
        SharedCounters c = cluster("a").counters();
        String k = p + "b";
        Duration window = Duration.ofSeconds(1);
        assertTrue(c.bucket(k, SharedCounters.BucketOp.TAKE, 2, window, 2).allowed());
        assertFalse(c.bucket(k, SharedCounters.BucketOp.TAKE, 2, window, 1).allowed());
        advance(Duration.ofMillis(700));
        assertTrue(c.bucket(k, SharedCounters.BucketOp.TAKE, 2, window, 1).allowed(), "1.4 tokens refilled");
    }

    @Test
    void bucketWithoutCapacityIsNoLimit() {
        SharedCounters c = cluster("a").counters();
        assertTrue(c.bucket(p + "b", SharedCounters.BucketOp.TAKE, 0, Duration.ofMinutes(1), 1_000_000).allowed());
    }

    // ---- leases

    @Test
    void leaseHasOneOwner() {
        LeaseLock l = cluster("a").locks();
        String n = p + "lease";
        assertTrue(l.acquire(n, "A", Duration.ofMinutes(1)));
        assertFalse(l.acquire(n, "B", Duration.ofMinutes(1)));
        assertTrue(l.acquire(n, "A", Duration.ofMinutes(1)), "the owner takes it again (renews)");
        assertEquals(Optional.of("A"), l.owner(n));
        assertTrue(l.renew(n, "A", Duration.ofMinutes(1)));
        assertFalse(l.renew(n, "B", Duration.ofMinutes(1)));
        assertFalse(l.release(n, "B"));
        assertTrue(l.release(n, "A"));
        assertEquals(Optional.empty(), l.owner(n));
        assertTrue(l.acquire(n, "B", Duration.ofMinutes(1)));
    }

    @Test
    void leaseExpiresWhenNotRenewed() {
        LeaseLock l = cluster("a").locks();
        String n = p + "lease";
        assertTrue(l.acquire(n, "A", SHORT));
        advance(PAST_SHORT);
        assertFalse(l.renew(n, "A", SHORT), "too late to renew");
        assertTrue(l.acquire(n, "B", Duration.ofMinutes(1)), "takeover after expiry");
        assertEquals(Optional.of("B"), l.owner(n));
    }

    @Test
    void leaseRenewKeepsIt() {
        LeaseLock l = cluster("a").locks();
        String n = p + "lease";
        assertTrue(l.acquire(n, "A", SHORT));
        advance(Duration.ofMillis(300));
        assertTrue(l.renew(n, "A", SHORT));
        advance(Duration.ofMillis(300));
        assertFalse(l.acquire(n, "B", SHORT), "renewed: still A's");
    }

    @Test
    void livenessShowsALiveNodeRefusesItsIdTwiceAndExpiresWhenTheNodeDies() {
        String id = p + "n1";
        NodeLiveness first = new NodeLiveness(cluster(id), SHORT).start();
        try {
            assertTrue(cluster(p + "other").alive(id));
            assertFalse(cluster(p + "other").alive(p + "never-started"));
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> new NodeLiveness(cluster(id), SHORT).start(), "a second live process with the same id");
            assertTrue(e.getMessage().contains("jllm.cluster.node-id"), e.getMessage());
        } finally {
            first.close();
        }
        assertFalse(cluster(p + "other").alive(id), "a clean stop gives the lease up");
        NodeLiveness again = new NodeLiveness(cluster(id), SHORT).start();
        assertTrue(cluster(p + "other").alive(id), "a restart under the same id");
        again.stopRenewing(); // the process dies: no release
        advance(PAST_SHORT);
        assertFalse(cluster(p + "other").alive(id), "expired after the TTL");
    }

    /** {@code node} seen by another process: its own cluster instance, cut from the backend while {@code cut}. */
    private static Cluster process(Cluster node, java.util.concurrent.atomic.AtomicBoolean cut) {
        return SharedTestBackend.cuttable(node, cut::get);
    }

    @Test
    void aProcessStartedWhileTheBackendIsDownIsNotLiveUntilARenewalTakesItsLease() {
        String id = p + "n2";
        var cut = new java.util.concurrent.atomic.AtomicBoolean(true);
        NodeLiveness l = new NodeLiveness(process(cluster(id), cut), SHORT).start();
        try {
            assertFalse(l.live(), "started without its lease");
            assertFalse(cluster(p + "other").alive(id));
            cut.set(false);
            await(l::live, "the lease taken by a renewal");
            assertTrue(cluster(p + "other").alive(id));
            assertFalse(l.lost());
        } finally {
            l.close();
        }
    }

    @Test
    void aSecondProcessWithTheIdOfALiveOneStartedDuringAnOutageNeverBecomesLive() {
        String id = p + "n3";
        NodeLiveness first = new NodeLiveness(process(cluster(id), new java.util.concurrent.atomic.AtomicBoolean()),
                SHORT).start();
        var cut = new java.util.concurrent.atomic.AtomicBoolean(true);
        NodeLiveness second = new NodeLiveness(process(cluster(id), cut), SHORT).start(); // no throw: backend down
        try {
            assertFalse(second.live());
            cut.set(false); // the backend is back: the id is the first's
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!second.lost() && System.nanoTime() < end) {
                assertFalse(second.live(), "the second never holds the lease");
                sleepQuietly(20);
            }
            assertTrue(second.lost(), "the second sees the id held by another process");
            assertFalse(second.live());
            assertEquals(first.owner(), second.holder());
            assertTrue(first.live(), "the first goes on");
            assertEquals(Optional.of(first.owner()), cluster(p + "other").locks().owner(Cluster.livenessLease(id)));
        } finally {
            second.close();
            first.close();
        }
    }

    @Test
    void aLiveProcessCutFromTheBackendLongerThanTheTtlStaysLive() {
        String id = p + "n4";
        var cut = new java.util.concurrent.atomic.AtomicBoolean();
        NodeLiveness l = new NodeLiveness(process(cluster(id), cut), SHORT).start();
        try {
            assertTrue(l.live());
            cut.set(true);
            advance(PAST_SHORT);
            sleepQuietly(SHORT.toMillis()); // several renewals fail
            assertTrue(l.live(), "renewals that fail do not end the liveness");
            cut.set(false);
            await(() -> cluster(p + "other").alive(id), "the lease taken again");
            assertTrue(l.live());
            assertFalse(l.lost());
        } finally {
            l.close();
        }
        assertFalse(l.live(), "not live once closed");
    }

    @Test
    void aProcessWhoseLeaseWasTakenByAnotherWithTheSameIdIsLostForGood() {
        String id = p + "n5";
        var cut = new java.util.concurrent.atomic.AtomicBoolean();
        NodeLiveness first = new NodeLiveness(process(cluster(id), cut), SHORT).start();
        NodeLiveness second = null;
        try {
            cut.set(true); // the first is cut off; its lease expires
            advance(PAST_SHORT);
            second = new NodeLiveness(process(cluster(id), new java.util.concurrent.atomic.AtomicBoolean()), SHORT)
                    .start();
            assertTrue(second.live());
            cut.set(false);
            await(first::lost, "the first sees its id held by another process");
            assertFalse(first.live());
            assertEquals(second.owner(), first.holder());
            sleepQuietly(SHORT.toMillis());
            assertFalse(first.live(), "lost for good, even if the lease came free");
            assertTrue(second.live());
        } finally {
            if (second != null) second.close();
            first.close();
        }
    }

    /**
     * Makes the backend lose every key (a server restarted without persistence). @return false when the backend under
     * test cannot: the test is skipped
     */
    protected boolean loseAllKeys() {
        return false;
    }

    @Test
    void aBackendThatLosesItsKeysEndsWithOneLiveProcessPerNodeId() {
        String id = p + "n6";
        NodeLiveness first = new NodeLiveness(process(cluster(id), new java.util.concurrent.atomic.AtomicBoolean()),
                SHORT).start();
        NodeLiveness second = null;
        try {
            org.junit.jupiter.api.Assumptions.assumeTrue(loseAllKeys(), "the backend cannot lose its keys");
            try { // races with the first's next renewal for the free lease
                second = new NodeLiveness(process(cluster(id), new java.util.concurrent.atomic.AtomicBoolean()),
                        SHORT).start();
            } catch (IllegalStateException e) { // the first took its lease back first
                assertTrue(e.getMessage().contains("jllm.cluster.node-id"), e.getMessage());
            }
            NodeLiveness s = second;
            await(() -> s == null || first.lost() || s.lost(), "the loser of the race gives up");
            sleepQuietly(SHORT.toMillis());
            boolean firstLive = first.live();
            boolean secondLive = s != null && s.live();
            assertTrue(firstLive ^ secondLive, "one live process: first " + firstLive + ", second " + secondLive);
        } finally {
            if (second != null) second.close();
            first.close();
        }
    }

    @Test
    void leaderRunsOncePerHold() {
        Cluster a = cluster("node-a");
        Cluster b = cluster("node-b");
        List<String> ran = new CopyOnWriteArrayList<>();
        assertTrue(a.runAsLeader(p + "job", SHORT, () -> ran.add("a")));
        assertFalse(b.runAsLeader(p + "job", SHORT, () -> ran.add("b")));
        advance(PAST_SHORT);
        assertTrue(b.runAsLeader(p + "job", SHORT, () -> ran.add("b")), "the hold ended: anyone may lead");
        assertEquals(List.of("a", "b"), ran);
    }

    // ---- signals

    @Test
    void signalsReachListenersWithTheOrigin() {
        Cluster a = cluster("node-a");
        List<ClusterSignals.Signal> got = new CopyOnWriteArrayList<>();
        Subscription s = a.signals().subscribe(p + "topic", got::add);
        try {
            a.signals().publish(p + "other", "ignored");
            a.signals().publish(p + "topic", "hello");
            await(() -> !got.isEmpty(), "the signal");
            assertEquals(new ClusterSignals.Signal(p + "topic", "node-a", "hello"), got.get(0));
        } finally {
            s.close();
        }
        a.signals().publish(p + "topic", "after close");
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertEquals(1, got.size(), "nothing after close");
        s.close(); // idempotent
    }

    @Test
    void aFailingSignalListenerDoesNotStopOthers() {
        Cluster a = cluster("node-a");
        List<String> got = new CopyOnWriteArrayList<>();
        try (Subscription bad = a.signals().subscribe(p + "t", x -> {
            throw new IllegalStateException("boom");
        }); Subscription good = a.signals().subscribe(p + "t", x -> got.add(x.payload()))) {
            a.signals().publish(p + "t", "one");
            await(() -> got.size() == 1, "the good listener");
        }
    }

    // ---- events

    @Test
    void eventsReadInOrderAfterAnId() {
        ClusterEvents e = cluster("a").events();
        String s = p + "stream";
        String id1 = e.append(s, "one", Duration.ofMinutes(1));
        String id2 = e.append(s, "two", Duration.ofMinutes(1));
        e.append(s, "three", Duration.ofMinutes(1));
        assertEquals(List.of("one", "two", "three"), e.read(s, null, 10).stream().map(ClusterEvents.Event::payload).toList());
        assertEquals(List.of("two", "three"), e.read(s, id1, 10).stream().map(ClusterEvents.Event::payload).toList());
        assertEquals(List.of("three"), e.read(s, id2, 10).stream().map(ClusterEvents.Event::payload).toList());
        assertEquals(List.of("one"), e.read(s, null, 1).stream().map(ClusterEvents.Event::payload).toList());
        assertEquals(List.of(), e.read(p + "none", null, 10));
    }

    @Test
    void eventsLastIsTheNewestKept() {
        ClusterEvents e = cluster("a").events();
        String s = p + "stream";
        assertTrue(e.last(s).isEmpty());
        e.append(s, "one", Duration.ofMinutes(1));
        String id2 = e.append(s, "two", Duration.ofMinutes(1));
        assertEquals(new ClusterEvents.Event(id2, "two"), e.last(s).orElseThrow());
        e.delete(s);
        assertTrue(e.last(s).isEmpty());
    }

    @Test
    void eventsSubscribeCatchesUpThenFollows() {
        ClusterEvents e = cluster("a").events();
        String s = p + "stream";
        String id1 = e.append(s, "one", Duration.ofMinutes(1));
        e.append(s, "two", Duration.ofMinutes(1));
        List<String> got = new CopyOnWriteArrayList<>();
        try (Subscription sub = e.subscribe(s, id1, ev -> got.add(ev.payload()))) {
            await(() -> got.size() == 1, "the catch-up");
            e.append(s, "three", Duration.ofMinutes(1));
            await(() -> got.size() == 2, "the live event");
            assertEquals(List.of("two", "three"), got);
        }
    }

    @Test
    void eventsSubscribeWithoutIdGetsOnlyNewOnes() {
        ClusterEvents e = cluster("a").events();
        String s = p + "stream";
        e.append(s, "old", Duration.ofMinutes(1));
        List<String> got = new CopyOnWriteArrayList<>();
        try (Subscription sub = e.subscribe(s, null, ev -> got.add(ev.payload()))) {
            sleepQuietly(200); // a shared backend starts listening on its own thread
            e.append(s, "new", Duration.ofMinutes(1));
            await(() -> got.size() == 1, "the new event");
            assertEquals(List.of("new"), got);
        }
    }

    @Test
    void eventsStreamExpiresAndDeletes() {
        ClusterEvents e = cluster("a").events();
        String s = p + "stream";
        e.append(s, "one", SHORT);
        advance(PAST_SHORT);
        assertEquals(List.of(), e.read(s, null, 10));
        e.append(s, "two", Duration.ofMinutes(1));
        assertTrue(e.delete(s));
        assertEquals(List.of(), e.read(s, null, 10));
        assertFalse(e.delete(s));
    }

    protected static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
