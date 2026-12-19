package org.kendar.llm.harness.agent;

import org.kendar.llm.harness.error.HarnessException;
import org.kendar.llm.harness.error.HarnessFailure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.context.CompactResult;
import org.kendar.llm.harness.llm.CancelToken;
import org.kendar.llm.harness.permission.ApprovalService;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.session.ChatSessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterUnavailableException;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Owns one run per chat at a time, buffers its events (replayable by seq) and supports cancellation.
 * <p>
 * On a shared cluster ({@link Cluster#shared}) a chat runs on one node at a time, the node that took its run lease, and
 * every node serves it: its events are shared (any node streams them, a reconnecting client catches up on any node),
 * and cancel, steer and approval answers reach the node that runs it (see {@link RunCluster}). When the cluster
 * backend is down, a subscriber gets the events of this node's runs only, and no run starts. {@code serializeRuns}
 * and {@code maxParallel} stay per node.
 * <p>
 * When the node that runs a chat dies, another node takes the run over once its lease expired (about
 * {@link RunCluster#LEASE_TTL}) and continues it from the last finished step ({@link AgentLoop#resume}). Lost with the
 * dead node: the messages queued for the run (steering, follow-ups), its open dialogs (their calls are answered as
 * interrupted), its sub-agents, and what the run kept in memory beyond the stored log (see {@code AgentLoop.resume}).
 */
public class AgentService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);
    private static final int MAX_BUFFERED_EVENTS = 2000;
    /**
     * How long the state of a chat (its buffered events) stays once its run is over and nobody subscribes: a client
     * reconnecting within it replays what it missed; later the chat's history is all there is.
     */
    static final long IDLE_EVICT_MS = TimeUnit.MINUTES.toMillis(15);
    /** At most one sweep for idle chats per this interval, done by the calls that touch a chat. */
    private static final long SWEEP_EVERY_MS = TimeUnit.MINUTES.toMillis(1);
    /** Evicted chats whose last seq is remembered, so their seqs go on instead of starting again at 1. */
    private static final int EVICTED_SEQS = 10_000;
    /** How long {@link #close()} waits for the runs it stopped to end. */
    static final long CLOSE_WAIT_MS = TimeUnit.SECONDS.toMillis(10);
    /** Events one subscriber may have waiting: a full replay plus live ones; beyond it the subscriber is dropped. */
    static final int SUBSCRIBER_QUEUE = MAX_BUFFERED_EVENTS + 2048;
    /** Last event of a subscriber that fell behind and was dropped: it reconnects and replays from its last seq. */
    public static final String DROPPED_EVENT = "subscriber_dropped";
    /**
     * Delivered live with seq 0, never buffered nor replayed. Streaming deltas, so a reconnecting client is not
     * replayed thousands of pieces (it gets the final {@code text} event instead), and {@code content_warning}: a
     * message to the user about a file just loaded, never kept anywhere.
     */
    public static final java.util.Set<String> TRANSIENT_EVENTS = java.util.Set.of("text_delta", "thinking_delta",
            "text_reset", org.kendar.llm.harness.safety.ContentWarnings.EVENT);

    public static class RunAlreadyActiveException extends HarnessException {
        public RunAlreadyActiveException(String chatId) {
            super("Chat " + chatId + " already has a run in progress");
        }
    }

    /** A run asked for after {@link #close()}. */
    public static class ShuttingDownException extends HarnessException {
        public ShuttingDownException() {
            super("The server is shutting down: no new run starts");
        }
    }

    private static final class ChatRun {
        final String chatId;
        final ArrayDeque<AgentEvent> events = new ArrayDeque<>();
        /** Guards {@link #events} and {@link #nextSeq}. */
        final ReentrantLock eventsLock = new ReentrantLock();
        /** Guards the run state (running, closing, queues); {@link #changed} is signalled when a run ends or closes. */
        final ReentrantLock lock = new ReentrantLock();
        final Condition changed = lock.newCondition();
        final List<Consumer<AgentEvent>> listeners = new CopyOnWriteArrayList<>();
        long nextSeq = 1;
        volatile boolean running;
        volatile boolean cancelRequested;
        /** The run has taken its last decision to finish; a new message must wait for it to end. */
        volatile boolean closing;
        volatile CancelToken token = new CancelToken();
        /**
         * The lease was lost to another node (or this node shut down): the run's events stay off the cluster until
         * this node starts the chat again (a cancelled tool may still report after the run ended), and the log is not
         * written until the run ends.
         */
        volatile boolean fenced;
        final java.util.concurrent.ConcurrentLinkedQueue<String> steering = new java.util.concurrent.ConcurrentLinkedQueue<>();
        final java.util.concurrent.ConcurrentLinkedQueue<String> followUp = new java.util.concurrent.ConcurrentLinkedQueue<>();
        /** Since when the chat has had no run, no subscriber and no call; see {@link #IDLE_EVICT_MS}. */
        volatile long idleSince = System.currentTimeMillis();
        /** Removed from {@link #runs}: whoever still holds it takes the chat's entry again. */
        volatile boolean evicted;

        ChatRun(String chatId, long nextSeq) {
            this.chatId = chatId;
            this.nextSeq = nextSeq;
        }
    }

    private final AgentLoop loop;
    private final ChatSessionService sessions;
    private final ApprovalService approvals;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, ChatRun> runs = new ConcurrentHashMap<>();
    /** The last seq of evicted chats, least recently evicted first. Guarded by itself. */
    private final java.util.LinkedHashMap<String, Long> evictedSeqs = new java.util.LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > EVICTED_SEQS;
        }
    };
    private volatile long nextSweep;
    private volatile boolean closed;

    private final boolean serializeRuns;
    private final Semaphore runSlot;
    /** The runs over the nodes of a shared cluster; null on a single node. */
    private final RunCluster shared;
    /** Called when a user message starts a turn (the first one of a run, a queued one, a steer or a follow-up). */
    private volatile Consumer<String> turnStart = chatId -> { };

    /** Sets what runs at the start of every user turn, e.g. opening a checkpoint for {@code /undo}. */
    public void onTurnStart(Consumer<String> turnStart) {
        this.turnStart = turnStart == null ? chatId -> { } : turnStart;
    }

    public AgentService(AgentLoop loop, ChatSessionService sessions, ApprovalService approvals, ObjectMapper mapper,
                        HarnessConfig config) {
        this(loop, sessions, approvals, mapper, config, 1, null);
    }

    /**
     * @param maxParallel chat runs allowed at once while {@code serializeRuns} is on ({@code -1} unlimited, 0 means 1)
     * @param cluster     the nodes this one shares its runs with; null or a {@code memory} cluster: this node alone
     */
    public AgentService(AgentLoop loop, ChatSessionService sessions, ApprovalService approvals, ObjectMapper mapper,
                        HarnessConfig config, int maxParallel, Cluster cluster) {
        this.runSlot = new Semaphore(maxParallel < 0 ? Integer.MAX_VALUE : Math.max(1, maxParallel), true);
        this.loop = loop;
        this.sessions = sessions;
        this.approvals = approvals;
        this.mapper = mapper;
        this.serializeRuns = config.serializeRuns();
        this.shared = cluster != null && cluster.shared() ? new RunCluster(cluster, mapper, new Handlers()) : null;
        if (loop.metrics() != null) loop.metrics().activeRuns(this::localRunning);
        if (shared != null) {
            approvals.onShown(a -> shared.shown(a, approvals.timeoutSeconds()));
            approvals.onDecided(d -> shared.decided(d.approval()));
            loop.subAgents().onActiveChange(chatId -> shared.publishAgents(chatId,
                    loop.subAgents().activeSubAgents(chatId)));
            loop.guards().onWorkspace((chatId, step) -> {
                ChatRun r = runs.get(chatId);
                // a stale run's snapshot is not the state of a finished step
                if (r == null || !r.fenced) shared.workspace(chatId, step);
            });
        }
    }

    /** What the other nodes ask of the runs of this node. */
    private final class Handlers implements RunCluster.Handlers {
        @Override
        public void cancel(String chatId, boolean kill) {
            ChatRun run = runs.get(chatId);
            if (run != null && run.running) cancelLocal(chatId, run, kill);
        }

        @Override
        public void steer(String chatId, String agentId, String text, boolean steering) {
            try {
                if (agentId == null) enqueue(chatId, text, steering);
                else loop.subAgents().steer(chatId, agentId, text);
            } catch (RuntimeException e) { // boundary: the sender has answered already: the chat is told
                log.info("Steer of chat {} from another node not applied: {}", chatId, e.getMessage());
                AgentService.this.notify(chatId, "warning", mapper.createObjectNode()
                        .put("message", "Message not delivered: " + HarnessFailure.publicMessage(e)));
            }
        }

        @Override
        public void resolve(String chatId, String approvalId, boolean approved, String edited, boolean remember,
                            boolean rememberDir) {
            approvals.resolve(chatId, approvalId, approved, edited, remember, rememberDir);
        }

        @Override
        public void leaseLost(String chatId, String holder) {
            log.error("The run lease of chat {} is held by node {}: the run of this node is stopped", chatId, holder);
            ChatRun run = runs.get(chatId);
            if (run == null || !run.running) return;
            // what the stale run would still save would overwrite the other node's log
            run.fenced = true;
            sessions.fence(chatId);
            publish(run, "warning", mapper.createObjectNode()
                    .put("message", "This chat is now run by another server; this run was stopped"));
            cancelLocal(chatId, run, true);
        }

        @Override
        public void takeOver(RunCluster.Orphan o) {
            String chatId = o.chatId();
            if (sessions.find(chatId).isEmpty()) {
                shared.abandon(chatId);
                return;
            }
            ChatRun run = lockedEntry(chatId);
            try {
                if (closed) return;
                if (run.running) return; // runs here already (its lease was lost and taken again): it goes on
                run.running = true;
                run.fenced = false;
                run.closing = false;
                run.cancelRequested = false;
                run.token = new CancelToken();
                run.steering.clear();
                run.followUp.clear();
            } finally {
                run.lock.unlock();
            }
            run.eventsLock.lock();
            try {
                run.events.clear();
            } finally {
                run.eventsLock.unlock();
            }
            // the run goes on: no new base, a subscriber still replays it from its start on the dead node
            continueSeqs(run);
            loop.taint().forget(chatId);
            approvals.reload(chatId);
            try {
                shared.recordRun(chatId, o.text(), o.start(), false);
            } catch (ClusterUnavailableException e) { // boundary: this run cannot fail over again
                log.warn("Run of chat {} not recorded: it cannot fail over again: {}", chatId, e.getMessage());
            }
            AgentLoop.Failover f = new AgentLoop.Failover(o.node(), o.start(), o.snapshotStep());
            executor.submit(() -> loop.inChatScope(chatId, () -> {
                execute(chatId, run, o.text(), f);
                return null;
            }));
        }
    }

    /**
     * Records a run that starts on a shared cluster, so another node can take it over when this one dies. Not
     * recorded when the backend does not answer: the run cannot fail over.
     */
    private void recordRun(String chatId, String userText) {
        if (shared == null) return;
        try {
            shared.recordRun(chatId, userText, sessions.messages(sessions.get(chatId)).size(), true);
        } catch (ClusterUnavailableException e) { // boundary: the run goes on without failover
            log.warn("Run of chat {} not recorded: it cannot fail over: {}", chatId, e.getMessage());
        }
    }

    /**
     * The state of the chat, made when there is none: its seqs go on from those of an evicted entry. Marks the chat as
     * used now, and now and then evicts the idle chats.
     */
    private ChatRun entry(String chatId) {
        long now = System.currentTimeMillis();
        if (now >= nextSweep) {
            nextSweep = now + SWEEP_EVERY_MS;
            evictIdle(now);
        }
        ChatRun run = runs.computeIfAbsent(chatId, id -> {
            Long last;
            synchronized (evictedSeqs) {
                last = evictedSeqs.remove(id);
            }
            return new ChatRun(id, last == null ? 1 : last + 1);
        });
        run.idleSince = now;
        return run;
    }

    /** {@link #entry} with its run lock held; never an evicted one. */
    private ChatRun lockedEntry(String chatId) {
        while (true) {
            ChatRun run = entry(chatId);
            run.lock.lock();
            if (!run.evicted) return run;
            run.lock.unlock();
        }
    }

    /**
     * Removes the chats idle for {@link #IDLE_EVICT_MS} at {@code now}: no run, no subscriber, no call. A client that
     * reconnects later replays nothing (the chat's history has it all) and gets the new events with seqs past the ones
     * it saw.
     */
    void evictIdle(long now) {
        for (String chatId : runs.keySet()) {
            runs.computeIfPresent(chatId, (id, run) -> evictable(run, now) ? null : run);
        }
    }

    /** Marks the run evicted when it is idle; never waits for its locks (they may be held by this thread). */
    private boolean evictable(ChatRun run, long now) {
        if (run.running || !run.listeners.isEmpty() || now - run.idleSince < IDLE_EVICT_MS) return false;
        if (run.lock.isHeldByCurrentThread() || !run.lock.tryLock()) return false;
        try {
            if (run.running || !run.eventsLock.tryLock()) return false;
            try {
                if (!run.listeners.isEmpty()) return false;
                run.evicted = true;
                if (run.nextSeq > 1) {
                    synchronized (evictedSeqs) {
                        evictedSeqs.put(run.chatId, run.nextSeq - 1);
                    }
                }
                return true;
            } finally {
                run.eventsLock.unlock();
            }
        } finally {
            run.lock.unlock();
        }
    }

    /** Takes the run lease on a shared cluster. @throws RunAlreadyActiveException when another node runs the chat */
    private void takeLease(String chatId) {
        if (shared != null && !shared.acquire(chatId)) throw new RunAlreadyActiveException(chatId);
    }

    private void releaseLease(String chatId) {
        if (shared != null) shared.release(chatId);
    }

    /**
     * On a shared cluster, before this node publishes to a chat: its seqs continue those of the cluster (the previous
     * run may have been on another node). Backend down: this node's own seqs.
     */
    private void continueSeqs(ChatRun run) {
        if (shared == null) return;
        long last;
        try {
            last = shared.lastSeq(run.chatId);
        } catch (ClusterUnavailableException e) {
            log.debug("Seqs of chat {} continue locally: {}", run.chatId, e.getMessage());
            return;
        }
        run.eventsLock.lock();
        try {
            run.nextSeq = Math.max(run.nextSeq, last + 1);
        } finally {
            run.eventsLock.unlock();
        }
    }

    /**
     * A run of a shared cluster starts on this node: the events after this point are the run's, and what this node
     * keeps of the chat in memory (taint, grants) is read again, since the previous run may have been elsewhere.
     */
    private void joinRun(ChatRun run) {
        if (shared == null) return;
        continueSeqs(run);
        shared.markBase(run.chatId);
        loop.taint().forget(run.chatId);
        approvals.reload(run.chatId);
    }

    /** True when this node runs the chat. */
    private boolean runsHere(String chatId) {
        ChatRun run = runs.get(chatId);
        return run != null && run.running;
    }

    /**
     * On a shared cluster: a message for a chat another node runs goes to that node.
     *
     * @return whether it was sent
     */
    private boolean forwardSteer(String chatId, String agentId, String text, boolean steering) {
        if (shared == null || runsHere(chatId)) return false;
        Optional<String> owner = shared.remoteOwner(chatId);
        if (owner.isEmpty()) return false;
        shared.sendSteer(owner.get(), chatId, agentId, text, steering);
        return true;
    }

    /** Starts a user turn asynchronously. @throws RunAlreadyActiveException if the chat is busy */
    public void start(String chatId, String userText) {
        sessions.get(chatId); // fail fast on unknown chat
        ChatRun run = lockedEntry(chatId);
        try {
            if (closed) throw new ShuttingDownException();
            if (run.running) throw new RunAlreadyActiveException(chatId);
            takeLease(chatId);
            run.running = true;
            run.fenced = false;
            run.closing = false;
            run.cancelRequested = false;
            run.token = new CancelToken();
            run.steering.clear();
            run.followUp.clear();
        } finally {
            run.lock.unlock();
        }
        // Events of earlier runs are already part of the persisted history; replaying them duplicates the chat
        run.eventsLock.lock();
        try {
            run.events.clear();
        } finally {
            run.eventsLock.unlock();
        }
        joinRun(run);
        recordRun(chatId, userText);
        executor.submit(() -> loop.inChatScope(chatId, () -> {
            execute(chatId, run, userText, null);
            return null;
        }));
    }

    /**
     * Queues a steering message for the active run: it is applied after the current round of tool calls (or as the next
     * turn when the answer in progress is final). Without an active run it starts one, like {@link #start}.
     *
     * @param agentId a running sub-agent of the chat (see {@link SubAgentRunner#steer}) to steer instead of the main
     *                agent; null or blank = the main agent
     * @throws IllegalArgumentException when {@code agentId} names no running sub-agent (on another node of a cluster:
     *                                  when that node runs none; an ambiguous name is reported on the chat's stream)
     */
    public void steer(String chatId, String agentId, String text) {
        if (agentId == null || agentId.isBlank()) {
            enqueue(chatId, text, true);
            return;
        }
        sessions.get(chatId);
        if (shared != null && !runsHere(chatId) && shared.remoteOwner(chatId).isPresent()
                && shared.agents(chatId).isEmpty()) {
            throw new IllegalArgumentException("No running sub-agent '" + agentId + "' (none is running)");
        }
        if (forwardSteer(chatId, agentId, text, true)) return;
        loop.subAgents().steer(chatId, agentId, text);
    }

    /** Queues a message that is applied only when the agent would otherwise finish. Starts a run when none is active. */
    public void followUp(String chatId, String text) {
        enqueue(chatId, text, false);
    }

    private void enqueue(String chatId, String text, boolean steering) {
        sessions.get(chatId);
        if (forwardSteer(chatId, null, text, steering)) return;
        ChatRun run = lockedEntry(chatId);
        long remaining = TimeUnit.SECONDS.toNanos(5);
        try {
            while (true) {
                if (run.running && !run.closing) {
                    (steering ? run.steering : run.followUp).add(text);
                    publish(run, "steer_queued", mapper.createObjectNode().put("text", text)
                            .put("kind", steering ? "steer" : "followup"));
                    return;
                }
                if (!run.running) {
                    start(chatId, text);
                    return;
                }
                if (remaining <= 0) throw new RunAlreadyActiveException(chatId);
                try {
                    remaining = run.changed.awaitNanos(remaining); // the run is finishing: wait for it, then start anew
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RunAlreadyActiveException(chatId);
                }
            }
        } finally {
            run.lock.unlock();
        }
    }

    /** @param failover what is known of the run when it is taken over from a dead node; null for a new run */
    private void execute(String chatId, ChatRun run, String userText, AgentLoop.Failover failover) {
        EventSink sink = (type, data) -> publish(run, type, data);
        if (failover == null) sink.emit("run_started", mapper.createObjectNode().put("text", userText));
        boolean locked = false;
        AgentLoop.Outcome outcome = AgentLoop.Outcome.FAILED;
        try {
            locked = acquireRunSlot(chatId, run, sink);
            if (run.token.isCancelled()) return;
            if (failover == null) maybeTitle(chatId, userText);
            AgentLoop.Inbox inbox = new AgentLoop.Inbox() {
                @Override
                public String pollSteering() {
                    return turnStarted(chatId, sink, run.steering.poll());
                }

                @Override
                public String pollFollowUp() {
                    return turnStarted(chatId, sink, run.followUp.poll());
                }
            };
            turnStarted(chatId, sink, userText);
            outcome = failover == null ? loop.run(chatId, userText, sink, run.token, inbox)
                    : loop.resume(chatId, userText, failover, sink, run.token, inbox);
            // a message queued just as the loop finished starts the next turn instead of being lost
            while (!run.token.isCancelled()) {
                String next;
                run.lock.lock();
                try {
                    next = run.steering.poll();
                    if (next == null) next = run.followUp.poll();
                    if (next == null) {
                        run.closing = true;
                        run.changed.signalAll();
                        break;
                    }
                } finally {
                    run.lock.unlock();
                }
                sink.emit("steer_applied", mapper.createObjectNode().put("text", next));
                turnStarted(chatId, sink, next);
                outcome = loop.run(chatId, next, sink, run.token, inbox);
            }
        } catch (Throwable t) { // boundary: run thread top level: any failure ends the run as FAILED
            log.error("Agent run failed for chat {}", chatId, t);
            outcome = AgentLoop.Outcome.FAILED;
            sink.emit("error", mapper.createObjectNode().put("message", HarnessFailure.publicMessage(t)));
        } finally {
            if (locked) runSlot.release();
            // not running any more before anyone hears run_finished (a client may start the next run at once); under
            // the run lock, so a new run's start() cannot clear the buffer between the two
            run.lock.lock();
            try {
                run.running = false;
                run.idleSince = System.currentTimeMillis();
                // outcome: how the last turn ended (completed, stuck, unverified, max_turns, ...), for embedders
                publish(run, "run_finished", mapper.createObjectNode().put("cancelled", run.cancelRequested)
                        .put("outcome", (run.cancelRequested ? AgentLoop.Outcome.CANCELLED : outcome).name()
                                .toLowerCase(java.util.Locale.ROOT)));
                // a stale run has no lease to give up; a run stopped by close() keeps its record for the takeover
                if (!run.fenced) releaseLease(chatId);
                if (run.fenced) sessions.unfence(chatId); // the stale run is over: this node writes the chat again
                run.changed.signalAll();
            } finally {
                run.lock.unlock();
            }
        }
    }

    /** Runs the turn-start callback for a user message that is about to be applied; passes the message through. */
    private String turnStarted(String chatId, EventSink sink, String text) {
        if (text == null) return null;
        try {
            turnStart.accept(chatId);
        } catch (RuntimeException e) { // boundary: a failed turn start is reported to the client
            log.warn("Turn start failed for chat {}: {}", chatId, e.getMessage());
            sink.emit("warning", mapper.createObjectNode()
                    .put("message", "Turn start failed (/undo may not see this turn): " + e.getMessage()));
        }
        return text;
    }

    /** Waits for the single run slot when serialization is on; returns whether a permit is held. */
    private boolean acquireRunSlot(String chatId, ChatRun run, EventSink sink) throws InterruptedException {
        if (!serializeRuns) return false;
        if (runSlot.tryAcquire()) return true;
        log.info("Chat {} queued behind another agent run", chatId);
        sink.emit("run_queued", mapper.createObjectNode());
        while (!run.token.isCancelled()) {
            if (runSlot.tryAcquire(500, TimeUnit.MILLISECONDS)) return true;
        }
        return false;
    }

    private void maybeTitle(String chatId, String userText) {
        ChatSessionData s = sessions.get(chatId);
        if ("New chat".equals(s.title())) {
            String t = userText.strip().replaceAll("\\s+", " ");
            sessions.setTitle(chatId, t.length() > 60 ? t.substring(0, 60) + "…" : t);
        }
    }

    /**
     * Buffers the event and delivers it. Publishers on different threads may deliver out of seq order: each
     * subscriber's {@link OrderedListener} puts them back in order.
     */
    private void publish(ChatRun run, String type, JsonNode data) {
        AgentEvent ev;
        List<Consumer<AgentEvent>> targets;
        if (TRANSIENT_EVENTS.contains(type)) {
            ev = new AgentEvent(0, type, data);
            for (Consumer<AgentEvent> l : run.listeners) {
                try {
                    if (l instanceof OrderedListener o) o.acceptTransient(ev);
                    else l.accept(ev);
                } catch (RuntimeException e) { // boundary: listener isolation: a failing listener is dropped
                    run.listeners.remove(l);
                }
            }
            if (shared != null && !run.fenced) shared.append(run.chatId, ev);
            return;
        }
        run.eventsLock.lock();
        try {
            ev = new AgentEvent(run.nextSeq++, type, data);
            run.events.addLast(ev);
            if (run.events.size() > MAX_BUFFERED_EVENTS) run.events.removeFirst();
            // the listeners registered when the seq was assigned: a later subscriber gets this event by replay
            targets = List.copyOf(run.listeners);
            // queued under the lock: the stream gets the events of the chat in seq order
            // not by a run whose lease another node took: its events would mix with that node's
            if (shared != null && !run.fenced) shared.append(run.chatId, ev);
        } finally {
            run.eventsLock.unlock();
        }
        for (Consumer<AgentEvent> l : targets) {
            try {
                l.accept(ev);
            } catch (RuntimeException e) { // boundary: listener isolation: a failing listener is dropped
                run.listeners.remove(l);
            }
        }
    }

    /**
     * Delivers events to one subscriber in seq order, without gaps or duplicates: an event that arrives ahead of
     * its turn is held until the ones before it arrived.
     */
    static final class OrderedListener implements Consumer<AgentEvent> {
        /** {@link #start} not called yet: events are held, deltas dropped. */
        static final long PENDING = -1;
        /** The first event that arrives sets the order (nothing is known of the chat's seqs). */
        static final long FIRST_SEEN = 0;
        private final Consumer<AgentEvent> target;
        private final java.util.TreeMap<Long, AgentEvent> held = new java.util.TreeMap<>();
        private final ReentrantLock lock = new ReentrantLock();
        private long next;

        /**
         * @param target must not block: it only hands the event over (see {@link Subscriber})
         * @param next   the first seq to deliver, {@link #FIRST_SEEN} or {@link #PENDING}
         */
        OrderedListener(Consumer<AgentEvent> target, long next) {
            this.target = target;
            this.next = next;
        }

        /** Ends {@link #PENDING}: delivers {@code replay} and the events held meanwhile, from {@code first} on. */
        void start(long first, List<AgentEvent> replay) {
            lock.lock();
            try {
                for (AgentEvent e : replay) held.putIfAbsent(e.seq(), e);
                next = first == FIRST_SEEN && !held.isEmpty() ? held.firstKey() : first;
                drain();
            } finally {
                lock.unlock();
            }
        }

        /** A streaming delta (seq 0): delivered at once, outside the seq order. */
        void acceptTransient(AgentEvent ev) {
            lock.lock();
            try {
                if (next != PENDING) target.accept(ev);
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void accept(AgentEvent ev) {
            lock.lock();
            try {
                if (next == PENDING) {
                    held.putIfAbsent(ev.seq(), ev);
                    return;
                }
                if (next == FIRST_SEEN) next = ev.seq();
                if (ev.seq() < next) return; // already delivered
                held.put(ev.seq(), ev);
                drain();
            } finally {
                lock.unlock();
            }
        }

        private void drain() {
            if (next <= FIRST_SEEN) return;
            held.headMap(next).clear(); // delivered by the replay already, or before what the subscriber asked for
            // a seq that never arrives (should not happen) must not hold the stream forever
            if (held.size() > MAX_BUFFERED_EVENTS) next = held.firstKey();
            for (AgentEvent e = held.remove(next); e != null; e = held.remove(next)) {
                next++;
                target.accept(e);
            }
        }
    }

    /**
     * One subscriber's bounded queue, drained by its own virtual thread: a slow consumer (a stalled SSE write) delays
     * neither the run nor other subscribers. When the queue overflows the subscriber is detached and its queue is
     * replaced by a final {@link #DROPPED_EVENT}; it reconnects and replays from its last seq.
     */
    static final class Subscriber {
        private static final AgentEvent STOP = new AgentEvent(0, "stop", null);
        private final java.util.concurrent.LinkedBlockingQueue<AgentEvent> queue;
        private final Consumer<AgentEvent> target;
        private final JsonNode droppedData;
        private final Runnable detach;
        private volatile boolean finished;

        Subscriber(Consumer<AgentEvent> target, int capacity, JsonNode droppedData, Runnable detach) {
            this.target = target;
            this.queue = new java.util.concurrent.LinkedBlockingQueue<>(capacity);
            this.droppedData = droppedData;
            this.detach = detach;
            Thread.ofVirtual().name("event-subscriber").start(this::drain);
        }

        /** Never blocks. */
        void offer(AgentEvent ev) {
            if (finished) return;
            if (queue.offer(ev)) return;
            finished = true;
            queue.clear();
            queue.add(new AgentEvent(0, DROPPED_EVENT, droppedData));
            queue.offer(STOP);
            detach.run();
        }

        /** Unsubscribed: pending events are discarded. */
        void close() {
            finished = true;
            queue.clear();
            queue.offer(STOP);
        }

        private void drain() {
            try {
                while (true) {
                    AgentEvent ev = queue.take();
                    if (ev == STOP) return;
                    target.accept(ev);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) { // boundary: listener isolation: a failing listener is dropped
                finished = true;
                detach.run();
            }
        }
    }

    /**
     * Publishes an event to the chat's stream outside of a run (e.g. "a login finished"): live subscribers get it at
     * once, a reconnecting one by replay until the next run starts. Unknown chats are ignored.
     */
    public void notify(String chatId, String type, JsonNode data) {
        if (chatId == null || type == null || sessions.find(chatId).isEmpty()) return;
        ChatRun run = entry(chatId);
        if (!run.running) continueSeqs(run);
        publish(run, type, data == null ? mapper.createObjectNode() : data);
    }

    /** Manual /compact. @throws RunAlreadyActiveException if a run is in progress */
    public CompactResult compact(String chatId, String focus) {
        sessions.get(chatId);
        ChatRun run = lockedEntry(chatId);
        try {
            if (closed) throw new ShuttingDownException();
            if (run.running) throw new RunAlreadyActiveException(chatId);
            takeLease(chatId);
            run.running = true;
            run.fenced = false;
        } finally {
            run.lock.unlock();
        }
        continueSeqs(run);
        try {
            CompactResult r = loop.compact(chatId, focus);
            if (r.changed()) {
                publish(run, "compaction", mapper.createObjectNode().put("tier", 2).put("manual", true)
                        .put("tokensBefore", r.tokensBefore()).put("estimatedTokens", r.tokensAfter()));
            }
            return r;
        } finally {
            run.lock.lock();
            try {
                run.running = false;
                run.idleSince = System.currentTimeMillis();
                releaseLease(chatId);
                run.changed.signalAll();
            } finally {
                run.lock.unlock();
            }
        }
    }

    public org.kendar.llm.harness.tools.ValidationMode validationMode(String chatId) {
        return loop.toolExecutor().validationMode(chatId);
    }

    public void validationMode(String chatId, org.kendar.llm.harness.tools.ValidationMode mode) {
        loop.toolExecutor().validationMode(chatId, mode);
    }

    /**
     * @param kill stop a running script (run_js) at once; otherwise it gets a grace period to clean up. A pending
     *             approval is dismissed as denied either way.
     */
    public void cancel(String chatId, boolean kill) {
        ChatRun run = runs.get(chatId);
        if (run != null && run.running) {
            cancelLocal(chatId, run, kill);
            return;
        }
        if (shared == null || shared.remoteOwner(chatId).isEmpty()) return;
        try {
            shared.sendCancel(chatId, kill);
        } catch (ClusterUnavailableException e) { // boundary: the run's node is out of reach; it ends by itself
            log.warn("Cancel of chat {} not sent to the node that runs it: {}", chatId, e.getMessage());
        }
    }

    private void cancelLocal(String chatId, ChatRun run, boolean kill) {
        run.cancelRequested = true;
        run.steering.clear();
        run.followUp.clear();
        if (kill) run.token.kill();
        else run.token.cancel();
        approvals.cancelAll(chatId);
    }

    /** The running sub-agents of the chat, on the node that runs it. */
    public List<ActiveSubAgent> activeSubAgents(String chatId) {
        List<ActiveSubAgent> here = loop.subAgents().activeSubAgents(chatId);
        if (!here.isEmpty() || shared == null || runsHere(chatId)) return here;
        try {
            return shared.remoteOwner(chatId).isPresent() ? shared.agents(chatId) : here;
        } catch (ClusterUnavailableException e) {
            return here;
        }
    }

    /** Whether a run (or a manual compaction) is in progress, on any node of a shared cluster. */
    public boolean isRunning(String chatId) {
        if (runsHere(chatId)) return true;
        if (shared == null) return false;
        try {
            return shared.owner(chatId).isPresent();
        } catch (ClusterUnavailableException e) {
            log.debug("Run state of chat {} on other nodes unknown: {}", chatId, e.getMessage());
            return false;
        }
    }

    /**
     * Removes what the shared cluster keeps of a chat that is being deleted (run streams, run record, dialog and
     * sub-agent copies), and this node's buffered events of the chat unless a client still subscribes.
     *
     * @throws IllegalStateException       when the chat is still running
     * @throws ClusterUnavailableException when the cluster backend does not answer
     */
    public void forgetChat(String chatId) {
        if (runsHere(chatId)) throw new IllegalStateException("chat " + chatId + " is still running on this node");
        if (shared != null) shared.forget(chatId);
        runs.computeIfPresent(chatId, (id, run) -> evictable(run, Long.MAX_VALUE) ? null : run);
        synchronized (evictedSeqs) {
            evictedSeqs.remove(chatId);
        }
    }

    /** How many runs are in progress on this node (the other nodes of a shared cluster not counted). */
    public int localRunning() {
        int n = 0;
        for (ChatRun r : runs.values()) if (r.running) n++;
        return n;
    }

    /**
     * The chats with a run in progress: on this node, and on the other nodes of a shared cluster (those of this node
     * only while its backend is down).
     */
    public java.util.Set<String> runningChats() {
        java.util.Set<String> out = new java.util.HashSet<>();
        runs.forEach((id, r) -> {
            if (r.running) out.add(id);
        });
        if (shared != null) {
            try {
                out.addAll(shared.runningChats());
            } catch (ClusterUnavailableException e) {
                log.debug("Runs of other nodes unknown: {}", e.getMessage());
            }
        }
        return out;
    }

    /** Sequence number of the last event published for the chat, on any node of a shared cluster (0 if none). */
    public long lastSeq(String chatId) {
        long last = 0;
        ChatRun run = runs.get(chatId);
        if (run != null) {
            run.eventsLock.lock();
            try {
                last = run.nextSeq - 1;
            } finally {
                run.eventsLock.unlock();
            }
        } else {
            synchronized (evictedSeqs) {
                last = evictedSeqs.getOrDefault(chatId, 0L);
            }
        }
        if (shared != null) {
            try {
                last = Math.max(last, shared.lastSeq(chatId));
            } catch (ClusterUnavailableException e) {
                log.debug("Last seq of chat {} known on this node only: {}", chatId, e.getMessage());
            }
        }
        return last;
    }

    /** Buffered events with seq greater than {@code afterSeq} (0 = everything buffered). */
    public List<AgentEvent> events(String chatId, long afterSeq) {
        ChatRun run = runs.get(chatId);
        if (run == null) return List.of();
        run.eventsLock.lock();
        try {
            return run.events.stream().filter(e -> e.seq() > afterSeq).toList();
        } finally {
            run.eventsLock.unlock();
        }
    }

    /**
     * Replays buffered events after {@code afterSeq}, then delivers live ones, without gaps or duplicates.
     * @return a handle that unsubscribes
     */
    public Runnable subscribe(String chatId, long afterSeq, Consumer<AgentEvent> listener) {
        while (true) {
            ChatRun run = entry(chatId);
            Runnable handle = null;
            if (shared != null) handle = subscribeShared(run, afterSeq, listener);
            if (handle == null) handle = subscribeLocal(run, afterSeq, listener);
            if (handle == null) continue; // evicted meanwhile: subscribe to the chat's new entry
            Runnable unsubscribe = handle;
            return () -> {
                unsubscribe.run();
                run.idleSince = System.currentTimeMillis();
            };
        }
    }

    /** @return null when the run was evicted before the listener was added */
    private Runnable subscribeLocal(ChatRun run, long afterSeq, Consumer<AgentEvent> listener) {
        OrderedListener[] ordered = new OrderedListener[1];
        Subscriber sub = new Subscriber(listener, SUBSCRIBER_QUEUE,
                mapper.createObjectNode().put("message", "subscriber too slow: reconnect and replay"),
                () -> run.listeners.remove(ordered[0]));
        List<AgentEvent> replay;
        // registration and snapshot under the lock that assigns seqs: every event is either replayed or delivered live
        run.eventsLock.lock();
        try {
            if (run.evicted) {
                sub.close();
                return null;
            }
            long last = run.nextSeq - 1;
            // a seq ahead of ours comes from before a restart (seqs start again at 1): replay everything buffered
            long from = afterSeq > last ? 0 : Math.max(0, afterSeq);
            replay = run.events.stream().filter(e -> e.seq() > from).toList();
            ordered[0] = new OrderedListener(sub::offer, replay.isEmpty() ? run.nextSeq : replay.get(0).seq());
            run.listeners.add(ordered[0]);
        } finally {
            run.eventsLock.unlock();
        }
        for (AgentEvent ev : replay) ordered[0].accept(ev);
        return () -> {
            run.listeners.remove(ordered[0]);
            sub.close();
        };
    }

    /**
     * On a shared cluster: the events of the chat from whichever node runs it. The subscriber joins the chat's feed
     * first, then reads the replay, so nothing falls between the two (what comes twice is dropped by seq); the local
     * listener also gets this node's own runs, which is all that is left when the backend goes down.
     *
     * @return null when the backend does not answer: the caller subscribes to this node only; or when the run was
     *         evicted
     */
    private Runnable subscribeShared(ChatRun run, long afterSeq, Consumer<AgentEvent> listener) {
        Runnable[] detach = {() -> { }};
        Subscriber sub = new Subscriber(listener, SUBSCRIBER_QUEUE,
                mapper.createObjectNode().put("message", "subscriber too slow: reconnect and replay"),
                () -> detach[0].run());
        OrderedListener ordered = new OrderedListener(sub::offer, OrderedListener.PENDING);
        org.kendar.llm.cluster.Subscription feed;
        try {
            feed = shared.feed(run.chatId, new RunCluster.FeedListener() {
                @Override
                public void event(AgentEvent ev) {
                    ordered.accept(ev);
                }

                @Override
                public void delta(AgentEvent ev) {
                    ordered.acceptTransient(ev);
                }
            });
        } catch (ClusterUnavailableException e) {
            log.debug("Events of chat {} from this node only: {}", run.chatId, e.getMessage());
            sub.close();
            return null;
        }
        run.eventsLock.lock();
        try {
            if (run.evicted) { // the caller finds it evicted too and subscribes to the chat's new entry
                feed.close();
                sub.close();
                return null;
            }
            run.listeners.add(ordered);
        } finally {
            run.eventsLock.unlock();
        }
        detach[0] = () -> {
            run.listeners.remove(ordered);
            feed.close();
        };
        RunCluster.Replay replay;
        try {
            replay = shared.replay(run.chatId, afterSeq);
        } catch (ClusterUnavailableException e) {
            log.debug("Events of chat {} from this node only: {}", run.chatId, e.getMessage());
            detach[0].run();
            sub.close();
            return null;
        }
        long first;
        if (!replay.events().isEmpty()) first = replay.events().get(0).seq();
        else if (replay.lastSeq() > 0 && afterSeq <= replay.lastSeq()) first = replay.lastSeq() + 1;
        else first = OrderedListener.FIRST_SEEN; // nothing known, or a seq from before the stream was emptied
        ordered.start(first, replay.events());
        return () -> {
            detach[0].run();
            sub.close();
        };
    }

    /** The open approval dialogs of the chat, on the node that runs it. */
    public List<ApprovalService.PendingApproval> pendingApprovals(String chatId) {
        List<ApprovalService.PendingApproval> here = approvals.pending(chatId);
        if (!here.isEmpty() || shared == null || runsHere(chatId)) return here;
        try {
            return shared.pending(chatId);
        } catch (ClusterUnavailableException e) {
            log.debug("Approvals of chat {} on other nodes unknown: {}", chatId, e.getMessage());
            return here;
        }
    }

    /**
     * Answers an open dialog; on a shared cluster the answer goes to the node that shows it.
     *
     * @param remember    allow the tool for the rest of the chat, sub-agents included
     * @param rememberDir allow file writes in the call's directory and below, for this chat
     * @return false when no such dialog is open
     * @throws ClusterUnavailableException when the dialog is not on this node and the backend does not answer: no
     *                                     answer is sent (fail closed)
     */
    public boolean resolveApproval(String chatId, String approvalId, boolean approved, String edited,
                                   boolean remember, boolean rememberDir) {
        if (approvals.resolve(chatId, approvalId, approved, edited, remember, rememberDir)) return true;
        if (shared == null || !shared.approvalOpen(chatId, approvalId)) return false;
        shared.sendApproval(chatId, approvalId, approved, edited, remember, rememberDir);
        return true;
    }

    /**
     * Stops the runs going on this node and waits for them to end, at most {@link #CLOSE_WAIT_MS}; no run starts
     * afterwards. On a single node a stopped run ends as cancelled. On a shared cluster it is stopped without writing
     * the chat any more: another node takes it over from its last stored step once this node is no longer alive; then
     * this node stops sharing its runs with the cluster (the leases go once the queued events are out). Safe to call
     * twice.
     */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        for (ChatRun run : runs.values()) {
            // under the run lock: a start() either sees closed or has set running before this looks
            run.lock.lock();
            try {
                if (!run.running) continue;
                if (shared != null) {
                    run.fenced = true;
                    sessions.fence(run.chatId);
                }
                cancelLocal(run.chatId, run, true);
            } finally {
                run.lock.unlock();
            }
        }
        awaitRuns(TimeUnit.MILLISECONDS.toNanos(CLOSE_WAIT_MS));
        if (shared != null) shared.close();
    }

    /** Waits until no run is going on this node, at most {@code nanos}. */
    private void awaitRuns(long nanos) {
        long deadline = System.nanoTime() + nanos;
        for (ChatRun run : runs.values()) {
            run.lock.lock();
            try {
                while (run.running) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        log.warn("The run of chat {} did not stop within {} ms of the shutdown", run.chatId,
                                CLOSE_WAIT_MS);
                        break;
                    }
                    run.changed.awaitNanos(left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } finally {
                run.lock.unlock();
            }
        }
    }
}
