package org.kendar.llm.harness.agent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/** {@link AgentService}: eviction of idle chats and the shutdown of the runs in progress. */
class AgentServiceLifecycleTest {

    @TempDir
    Path base;
    Rig rig;
    AgentService service;
    final CountDownLatch inTool = new CountDownLatch(1);

    @BeforeEach
    void setUp() {
        rig = new Rig(base);
        service = new AgentService(rig.loop, rig.sessions, rig.approvals, MAPPER, rig.config);
        // runs until the run is cancelled
        rig.register(tool("block", "G", ToolKind.READ_ONLY, (c, in) -> {
            inTool.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!c.run().cancelled().getAsBoolean() && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return "stopped";
        }));
    }

    @AfterEach
    void tearDown() {
        service.close();
    }

    private void runToEnd(String chat, String text) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        Runnable unsubscribe = service.subscribe(chat, service.lastSeq(chat), e -> {
            if (e.type().equals("run_finished")) done.countDown();
        });
        service.start(chat, text);
        assertTrue(done.await(5, TimeUnit.SECONDS));
        unsubscribe.run();
    }

    private static long afterGrace() {
        return System.currentTimeMillis() + AgentService.IDLE_EVICT_MS + 1000;
    }

    /**
     * Sweeps after the grace period until the chat is evicted. A sweep never waits for a chat's locks, and the run
     * thread still holds them for a moment after {@code run_finished}: such a chat is left for the next sweep.
     */
    private boolean evictedAfterGrace(String chat) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            service.evictIdle(afterGrace());
            if (service.events(chat, 0).isEmpty()) return true;
            if (System.nanoTime() > end) return false;
            Thread.sleep(5);
        }
    }

    @Test
    void anIdleChatIsEvictedAndItsSeqsGoOn() throws Exception {
        String chat = rig.newChat();
        rig.model.enqueue(text("one"), text("two"));
        runToEnd(chat, "go");
        long last = service.lastSeq(chat);
        assertTrue(last > 0);
        assertFalse(service.events(chat, 0).isEmpty());

        service.evictIdle(System.currentTimeMillis());
        assertFalse(service.events(chat, 0).isEmpty(), "evicted within the grace period");

        assertTrue(evictedAfterGrace(chat));
        assertEquals(last, service.lastSeq(chat));

        // a client that saw the last seq reconnects: it gets the next run's events, numbered after the ones it saw
        List<AgentEvent> got = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(1);
        service.subscribe(chat, last, e -> {
            got.add(e);
            if (e.type().equals("run_finished")) done.countDown();
        });
        service.start(chat, "again");
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(last + 1, got.get(0).seq());
        assertEquals("run_started", got.get(0).type());
    }

    @Test
    void aSubscribedChatStaysUntilItsLastSubscriberLeaves() throws Exception {
        String chat = rig.newChat();
        rig.model.enqueue(text("one"));
        runToEnd(chat, "go");
        Runnable unsubscribe = service.subscribe(chat, 0, e -> { });

        service.evictIdle(afterGrace());
        assertFalse(service.events(chat, 0).isEmpty());

        unsubscribe.run();
        service.evictIdle(System.currentTimeMillis());
        assertFalse(service.events(chat, 0).isEmpty(), "the grace period starts when the subscriber leaves");
        assertTrue(evictedAfterGrace(chat));
    }

    @Test
    void aRunningChatIsNeverEvicted() throws Exception {
        String chat = rig.newChat();
        rig.model.enqueue(toolUse("t1", "block", "{}"), text("done"));
        service.start(chat, "go");
        assertTrue(inTool.await(5, TimeUnit.SECONDS));

        service.evictIdle(afterGrace());
        assertTrue(service.isRunning(chat));
        assertFalse(service.events(chat, 0).isEmpty());
        service.cancel(chat, true);
    }

    @Test
    void closeStopsTheRunsInProgressAndWaitsForThem() throws Exception {
        String chat = rig.newChat();
        rig.model.enqueue(toolUse("t1", "block", "{}"), text("should not be asked"));
        service.start(chat, "go");
        assertTrue(inTool.await(5, TimeUnit.SECONDS));

        long t0 = System.nanoTime();
        service.close();
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        assertFalse(service.isRunning(chat), "close returned while the run was still going");
        assertTrue(tookMs < AgentService.CLOSE_WAIT_MS, "took " + tookMs + " ms");
        AgentEvent finished = service.events(chat, 0).stream().filter(e -> e.type().equals("run_finished"))
                .findFirst().orElseThrow();
        assertTrue(finished.data().get("cancelled").asBoolean());
        assertEquals("cancelled", finished.data().get("outcome").asText());
        assertEquals(1, rig.model.requests.size());

        assertThrows(AgentService.ShuttingDownException.class, () -> service.start(chat, "more"));
        service.close(); // twice is fine
    }
}
