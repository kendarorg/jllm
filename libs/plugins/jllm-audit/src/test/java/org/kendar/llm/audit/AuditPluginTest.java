package org.kendar.llm.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.audit.AuditHead;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;
import org.kendar.llm.harness.audit.AuditWriteException;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.plugin.PluginRegistrar;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class AuditPluginTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Keeps the records; {@code gate} holds the writer until released. */
    static final class MemoryStore implements AuditStore {
        final List<AuditRecord> records = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch gate;
        final CountDownLatch entered = new CountDownLatch(1);
        Instant purgedBefore;
        volatile boolean failing;

        MemoryStore(CountDownLatch gate) {
            this.gate = gate;
        }

        @Override
        public void append(List<AuditRecord> batch) {
            entered.countDown();
            if (failing) throw new AuditWriteException("disk full");
            try {
                if (gate != null) gate.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            records.addAll(batch);
        }

        @Override
        public Optional<AuditHead> head() {
            synchronized (records) {
                if (records.isEmpty()) return Optional.empty();
                AuditRecord r = records.get(records.size() - 1);
                return Optional.of(new AuditHead(r.id(), records.size(), "h" + records.size(), r.action()));
            }
        }

        @Override
        public List<AuditRecord> query(AuditQuery q) {
            return List.of();
        }

        @Override
        public int purgeBefore(Instant cutoff) {
            purgedBefore = cutoff;
            return 0;
        }

        @Override
        public AuditVerification verify() {
            return AuditVerification.valid(records.size(), null);
        }

        @Override
        public long failures() {
            return 0;
        }

        @Override
        public void close() {
        }
    }

    /** Collects the hooks a plugin registers. */
    static final class Hooks implements PluginRegistrar {
        private final org.kendar.llm.harness.plugin.ServiceRegistry services = new org.kendar.llm.harness.plugin.ServiceRegistry();

        final Map<HookEvent, List<Hook>> hooks = new EnumMap<>(HookEvent.class);

        @Override
        public PluginRegistrar hook(HookEvent event, Hook hook) {
            hooks.computeIfAbsent(event, k -> new ArrayList<>()).add(hook);
            return this;
        }

        void fire(HookContext c) {
            for (Hook h : hooks.getOrDefault(c.event(), List.of())) {
                try {
                    h.run(c);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        }

        /** Runs the hooks of the event; the first denial, else allow. */
        HookResult run(HookContext c) {
            for (Hook h : hooks.getOrDefault(c.event(), List.of())) {
                try {
                    HookResult r = h.run(c);
                    if (r != null && r.denied()) return r;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return HookResult.allow();
        }

        @Override
        public PluginRegistrar tool(org.kendar.llm.harness.tools.HarnessTool tool) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PluginRegistrar command(String name, String description,
                                       org.kendar.llm.harness.commands.CustomCommand command) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PluginRegistrar documentReader(org.kendar.llm.harness.tools.DocumentReader reader) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PluginRegistrar replaces(String toolName) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PluginRegistrar toolNameCheck(java.util.function.Consumer<java.util.Collection<String>> check) {
            throw new UnsupportedOperationException();
        }

        @Override
        public org.kendar.llm.harness.plugin.PluginSettings pluginSettings() {
            return null;
        }

        @Override
        public org.kendar.llm.harness.plugin.PluginConnections connections() {
            return null;
        }

        @Override
        public org.kendar.llm.harness.plugin.ServiceRegistry services() {
            return services;
        }

        @Override
        public org.kendar.llm.harness.tools.ToolCatalog catalog() {
            throw new UnsupportedOperationException();
        }
    }

    private static AuditPlugin.Options options(int capacity, AuditPlugin.OnFull onFull, boolean toolArgs) {
        return new AuditPlugin.Options(capacity, onFull, AuditPlugin.OnWriteFailure.LOG, toolArgs, 0, Duration.ZERO, "node-1",
                chat -> "bob", Clock.systemUTC());
    }

    private static HookContext audit(String action) {
        ObjectNode e = MAPPER.createObjectNode();
        e.put("action", action);
        e.put("actor", "admin");
        e.put("target", "dev");
        e.put("detail", "scope changed");
        return HookContext.audit(e, "admin " + action + " dev");
    }

    @Test
    void recordsEveryEventKindWithoutSecretsOrOutput() {
        MemoryStore store = new MemoryStore(null);
        try (AuditPlugin plugin = new AuditPlugin(store, options(100, AuditPlugin.OnFull.BLOCK, false))) {
            Hooks h = new Hooks();
            plugin.install(h);
            h.fire(audit("role.save"));
            ObjectNode change = MAPPER.createObjectNode().put("user", "ann").put("from", "guest").put("to", "dev")
                    .put("group", "g-dev").put("reason", "matched");
            h.fire(HookContext.roleChanged(change, "summary"));
            ObjectNode input = MAPPER.createObjectNode().put("command", "curl -H 'Authorization: sk-SECRET-123' x");
            h.fire(HookContext.postTool("c1", "bash", input, "TOOL-OUTPUT-SECRET", false, 12L));
            h.fire(HookContext.before(HookEvent.PRE_AGENT, "c1", HookContext.MAIN, "PROMPT-SECRET"));
            h.fire(HookContext.after(HookEvent.POST_AGENT, "c1", HookContext.MAIN, "ANSWER-SECRET", true));
            assertTrue(plugin.flush(Duration.ofSeconds(10)));
        }
        List<AuditRecord> r = store.records;
        assertEquals(List.of("role.save", "role.changed", "tool.call", "run.start", "run.end"),
                r.stream().map(AuditRecord::action).toList());
        assertEquals("admin", r.get(0).actor());
        assertEquals("ann", r.get(1).target());
        assertEquals("idp", r.get(1).actor());
        assertEquals("bash", r.get(2).target());
        assertEquals("bob", r.get(2).actor(), "the actor of a chat event is the chat's user");
        assertEquals("c1", r.get(2).chatId());
        assertEquals("node-1", r.get(2).node());
        assertTrue(r.get(2).detail().startsWith("ok, 12 ms"));
        assertEquals("error", r.get(4).detail());
        String all = r.toString();
        for (String secret : List.of("sk-SECRET-123", "TOOL-OUTPUT-SECRET", "PROMPT-SECRET", "ANSWER-SECRET")) {
            assertFalse(all.contains(secret), "recorded: " + secret);
        }
    }

    @Test
    void toolArgumentsOnlyWhenAskedAndCut() {
        MemoryStore store = new MemoryStore(null);
        try (AuditPlugin plugin = new AuditPlugin(store, options(100, AuditPlugin.OnFull.BLOCK, true))) {
            Hooks h = new Hooks();
            plugin.install(h);
            ObjectNode input = MAPPER.createObjectNode().put("path", "a.txt").put("content", "x".repeat(5000));
            h.fire(HookContext.postTool("c1", "write_file", input, "TOOL-OUTPUT", false, 1L));
            assertTrue(plugin.flush(Duration.ofSeconds(10)));
        }
        String detail = store.records.get(0).detail();
        assertTrue(detail.contains("\"path\":\"a.txt\""), detail);
        assertTrue(detail.length() < AuditPlugin.MAX_ARGS + 50, "cut: " + detail.length());
        assertFalse(detail.contains("TOOL-OUTPUT"));
    }

    @Test
    void fullQueueDropsAndCountsInDropMode() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        MemoryStore store = new MemoryStore(gate);
        try (AuditPlugin plugin = new AuditPlugin(store, options(2, AuditPlugin.OnFull.DROP, false))) {
            Hooks h = new Hooks();
            plugin.install(h);
            h.fire(audit("a.0"));
            assertTrue(store.entered.await(10, TimeUnit.SECONDS)); // the writer holds a.0 and waits on the gate
            for (int i = 1; i <= 5; i++) h.fire(audit("a." + i)); // 2 fit in the queue, 3 dropped
            assertEquals(3, plugin.dropped());
            gate.countDown();
            assertTrue(plugin.flush(Duration.ofSeconds(10)));
        }
        assertEquals(List.of("a.0", "a.1", "a.2"), store.records.stream().map(AuditRecord::action).toList());
    }

    @Test
    void fullQueueBlocksByDefault() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        MemoryStore store = new MemoryStore(gate);
        try (AuditPlugin plugin = new AuditPlugin(store, options(1, AuditPlugin.OnFull.BLOCK, false))) {
            Hooks h = new Hooks();
            plugin.install(h);
            h.fire(audit("a.0"));
            assertTrue(store.entered.await(10, TimeUnit.SECONDS));
            h.fire(audit("a.1")); // fills the queue
            AtomicBoolean done = new AtomicBoolean();
            Thread caller = new Thread(() -> {
                h.fire(audit("a.2"));
                done.set(true);
            });
            caller.start();
            caller.join(300);
            assertFalse(done.get(), "the caller waits for room");
            gate.countDown();
            caller.join(10_000);
            assertTrue(done.get());
            assertTrue(plugin.flush(Duration.ofSeconds(10)));
            assertEquals(0, plugin.dropped());
        }
        assertEquals(List.of("a.0", "a.1", "a.2"), store.records.stream().map(AuditRecord::action).toList());
    }

    @Test
    void retentionPurgesOlderThanTheDays() {
        MemoryStore store = new MemoryStore(null);
        Clock clock = Clock.fixed(Instant.parse("2026-06-10T00:00:00Z"), ZoneOffset.UTC);
        try (AuditPlugin plugin = new AuditPlugin(store, new AuditPlugin.Options(10, AuditPlugin.OnFull.BLOCK,
                AuditPlugin.OnWriteFailure.LOG, false, 30, Duration.ZERO, null, null, clock))) {
            plugin.sweep();
        }
        assertEquals(Instant.parse("2026-05-11T00:00:00Z"), store.purgedBefore);
    }

    @Test
    void closeWritesWhatIsQueued() {
        MemoryStore store = new MemoryStore(null);
        AuditPlugin plugin = new AuditPlugin(store, options(1000, AuditPlugin.OnFull.BLOCK, false));
        Hooks h = new Hooks();
        plugin.install(h);
        for (int i = 0; i < 500; i++) h.fire(audit("a." + i));
        plugin.close();
        assertEquals(500, store.records.size());
    }

    private static AuditPlugin.Options failClosed(Duration anchors) {
        return new AuditPlugin.Options(10, AuditPlugin.OnFull.BLOCK, AuditPlugin.OnWriteFailure.FAIL, false, 0, anchors,
                "node-1", chat -> "bob", Clock.systemUTC());
    }

    @Test
    void failModeWritesInTheHookAndDeniesWhenTheStoreFails() {
        MemoryStore store = new MemoryStore(null);
        try (AuditPlugin plugin = new AuditPlugin(store, failClosed(Duration.ZERO))) {
            Hooks h = new Hooks();
            plugin.install(h);
            assertFalse(h.run(HookContext.before(HookEvent.PRE_AGENT, "c1", HookContext.MAIN, "p")).denied());
            assertEquals(List.of("run.start"), store.records.stream().map(AuditRecord::action).toList(),
                    "written before the hook returned");
            assertEquals("bob", store.records.get(0).actor(), "the actor of the chat is looked up in the hook");

            store.failing = true;
            for (HookContext c : List.of(audit("role.save"),
                    HookContext.roleChanged(MAPPER.createObjectNode().put("user", "ann"), "s"),
                    HookContext.postTool("c1", "bash", null, "out", false, 1L),
                    HookContext.before(HookEvent.PRE_AGENT, "c1", HookContext.MAIN, "p"),
                    HookContext.after(HookEvent.POST_AGENT, "c1", HookContext.MAIN, "a", false))) {
                HookResult r = h.run(c);
                assertTrue(r.denied(), c.event() + " is denied");
                assertEquals(AuditPlugin.DENIED, r.denyReason());
            }
            assertEquals(1, store.records.size());

            store.failing = false;
            assertFalse(h.run(audit("role.save")).denied());
            assertEquals(2, store.records.size());
        }
    }

    @Test
    void logModeGoesOnWhenTheStoreFails() {
        MemoryStore store = new MemoryStore(null);
        store.failing = true;
        try (AuditPlugin plugin = new AuditPlugin(store, options(100, AuditPlugin.OnFull.BLOCK, false))) {
            Hooks h = new Hooks();
            plugin.install(h);
            assertFalse(h.run(audit("role.save")).denied());
            assertFalse(h.run(HookContext.before(HookEvent.PRE_AGENT, "c1", HookContext.MAIN, "p")).denied());
            assertTrue(plugin.flush(Duration.ofSeconds(10)), "the writer survives the failure");
            store.failing = false;
            h.fire(audit("after"));
            assertTrue(plugin.flush(Duration.ofSeconds(10)));
        }
        assertEquals(List.of("after"), store.records.stream().map(AuditRecord::action).toList());
    }

    @Test
    void anchorRecordsTheHeadAndSkipsWhenNothingChanged() {
        MemoryStore store = new MemoryStore(null);
        try (AuditPlugin plugin = new AuditPlugin(store, failClosed(Duration.ZERO))) {
            Hooks h = new Hooks();
            plugin.install(h);
            plugin.anchor();
            assertEquals(0, store.records.size(), "an empty store has nothing to anchor");

            h.run(audit("role.save"));
            AuditRecord named = store.records.get(0);
            plugin.anchor();
            assertEquals(2, store.records.size());
            AuditRecord a = store.records.get(1);
            assertEquals(AuditHead.ANCHOR, a.action());
            assertEquals("system", a.actor());
            assertEquals(named.id(), a.target());
            assertEquals(new AuditHead(named.id(), 1, "h1", null), AuditHead.ofAnchor(a));

            plugin.anchor();
            assertEquals(2, store.records.size(), "the head is an anchor: nothing new");

            h.run(audit("role.delete"));
            plugin.anchor();
            assertEquals(4, store.records.size());
            assertEquals(new AuditHead(store.records.get(2).id(), 3, "h3", null), AuditHead.ofAnchor(store.records.get(3)));
        }
    }

    @Test
    void anchorIsScheduledAtTheInterval() throws Exception {
        MemoryStore store = new MemoryStore(null);
        try (AuditPlugin plugin = new AuditPlugin(store, failClosed(Duration.ofMillis(50)))) {
            Hooks h = new Hooks();
            plugin.install(h);
            h.run(audit("role.save"));
            long end = System.nanoTime() + 10_000_000_000L;
            while (store.records.size() < 2 && System.nanoTime() < end) Thread.sleep(20);
            Thread.sleep(300); // several more intervals: the head is the anchor, nothing is added
            assertEquals(List.of("role.save", AuditHead.ANCHOR), store.records.stream().map(AuditRecord::action).toList());
        }
    }

    @Test
    void describesItselfWithoutSettings() throws Exception {
        try (AuditPlugin plugin = new AuditPlugin(new MemoryStore(null), AuditPlugin.Options.defaults())) {
            assertFalse(plugin.describe().description().isBlank());
            assertTrue(plugin.describe().fields().isEmpty());
        }
    }
}
