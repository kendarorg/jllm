package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.tools.ToolContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.MAPPER;
import static org.kendar.llm.harness.HarnessTestSupport.json;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Per-sub-agent and per-batch timeouts of the {@code task} tool. */
class SubAgentTimeoutTest {

    @TempDir
    Path base;

    private static ToolContext auto(Path dir) {
        return new ToolContext("c1", dir, dir, false, "t-1", PermissionMode.AUTO, null);
    }

    private static SubAgentTool tool(SubAgentRunner runner, Duration agent, Duration batch) {
        return new SubAgentTool(() -> runner, MAPPER, new AgentCatalog(List.of()), true, id -> new org.kendar.llm.harness.auth.RunLimits(agent, batch, false, 3, 20));
    }

    /** Blocks until interrupted; counts the interruptions. */
    private static SubAgentRunner hanging(AtomicInteger interrupted, CountDownLatch entered) {
        SubAgentRunner loop = mock(SubAgentRunner.class);
        try {
            when(loop.run(any())).thenAnswer(i -> {
                entered.countDown();
                try {
                    new CountDownLatch(1).await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interrupted.incrementAndGet();
                    throw e;
                }
                return "late";
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return loop;
    }

    @Test
    void rejectsNonPositiveTimeouts() {
        var ext = org.kendar.llm.harness.HarnessConfig.TurnExtension.defaults();
        assertThrows(IllegalArgumentException.class,
                () -> org.kendar.llm.harness.auth.RunLimits.of(Duration.ZERO, Duration.ofSeconds(1), ext));
        assertThrows(IllegalArgumentException.class,
                () -> org.kendar.llm.harness.auth.RunLimits.of(Duration.ofSeconds(1), Duration.ofSeconds(-1), ext));
        assertThrows(IllegalArgumentException.class,
                () -> org.kendar.llm.harness.auth.RunLimits.of(null, Duration.ofSeconds(1), ext));
        assertThrows(IllegalArgumentException.class,
                () -> org.kendar.llm.harness.auth.RunLimits.of(Duration.ofSeconds(1), null, ext));
    }

    @Test
    void slowSubAgentTimesOutAndIsCancelledWhileOthersFinish() throws Exception {
        AtomicInteger interrupted = new AtomicInteger();
        SubAgentRunner loop = mock(SubAgentRunner.class);
        when(loop.run(any())).thenAnswer(i -> {
            SubAgentRequest r = i.getArgument(0);
            if ("slow".equals(r.prompt())) {
                try {
                    new CountDownLatch(1).await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interrupted.incrementAndGet();
                    throw e;
                }
            }
            return "done " + r.prompt();
        });
        SubAgentTool tool = tool(loop, Duration.ofMillis(300), Duration.ofSeconds(30));

        JsonNode r = MAPPER.readTree(tool.execute(new ToolContext("c1", base), json("{'prompts':['fast','slow']}")));

        assertEquals("ok", r.get(0).get("status").asText());
        assertEquals("timeout", r.get(1).get("status").asText());
        assertTrue(r.get(1).get("warning").asText().contains("timeout"));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (interrupted.get() == 0 && System.nanoTime() < end) Thread.sleep(20);
        assertEquals(1, interrupted.get(), "the timed-out sub-agent was interrupted");
    }

    @Test
    void batchTimeoutCancelsWhatIsStillRunning() throws Exception {
        AtomicInteger interrupted = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(2);
        SubAgentTool tool = tool(hanging(interrupted, entered), Duration.ofSeconds(60), Duration.ofMillis(300));

        long t0 = System.nanoTime();
        JsonNode r = MAPPER.readTree(tool.execute(new ToolContext("c1", base), json("{'prompts':['a','b']}")));

        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0) < 10);
        assertEquals("timeout", r.get(0).get("status").asText());
        assertEquals("timeout", r.get(1).get("status").asText());
        assertTrue(r.get(0).get("warning").asText().contains("batch"));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (interrupted.get() < 2 && System.nanoTime() < end) Thread.sleep(20);
        assertEquals(2, interrupted.get());
    }

    @Test
    void serialAgentClockStartsWhenItRunsNotWhenItQueues() throws Exception {
        SubAgentRunner loop = mock(SubAgentRunner.class);
        when(loop.run(any())).thenAnswer(i -> {
            Thread.sleep(250);
            return "ok";
        });
        // two serial agents of 250ms each: the second waits 250ms in the queue and still has its own 600ms
        SubAgentTool tool = tool(loop, Duration.ofMillis(600), Duration.ofSeconds(30));
        ToolContext ctx = auto(Files.createDirectories(base.resolve("q")));

        JsonNode r = MAPPER.readTree(tool.execute(ctx, json("{'prompts':['a','b']}")));

        assertEquals("ok", r.get(0).get("status").asText());
        assertEquals("ok", r.get(1).get("status").asText());
    }

    @Test
    void workDirLockIsReleasedWhenATimedOutWriterIsCancelled() throws Exception {
        AtomicInteger interrupted = new AtomicInteger();
        SubAgentRunner stuck = hanging(interrupted, new CountDownLatch(1));
        Path dir = Files.createDirectories(base.resolve("w"));
        ToolContext ctx = auto(dir);
        JsonNode r = MAPPER.readTree(tool(stuck, Duration.ofMillis(300), Duration.ofSeconds(30))
                .execute(ctx, json("{'prompts':['x']}")));
        assertEquals("timeout", r.get(0).get("status").asText());

        // the next writer on the same directory is not blocked behind the cancelled one
        SubAgentRunner quick = mock(SubAgentRunner.class);
        when(quick.run(any())).thenReturn("next");
        long t0 = System.nanoTime();
        JsonNode r2 = MAPPER.readTree(tool(quick, Duration.ofSeconds(30), Duration.ofSeconds(30))
                .execute(ctx, json("{'prompts':['y']}")));
        assertEquals("ok", r2.get(0).get("status").asText());
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0) < 5);
    }
}
