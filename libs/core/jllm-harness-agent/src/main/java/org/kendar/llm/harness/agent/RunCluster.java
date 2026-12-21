package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterEvents;
import org.kendar.llm.cluster.ClusterSignals;
import org.kendar.llm.cluster.ClusterUnavailableException;
import org.kendar.llm.cluster.Subscription;
import org.kendar.llm.harness.permission.ApprovalService.PendingApproval;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The runs of {@link AgentService} on a shared cluster ({@link Cluster#shared}): what lets any node watch, steer,
 * cancel and approve a run that another node executes. Not used on the single-node {@code memory} cluster.
 * <ul>
 *   <li>Run lease {@code run:<chat>} ({@link org.kendar.llm.cluster.LeaseLock}): a run starts only in the process that
 *       takes it, renewed every {@link #RENEW_EVERY} while the run lives, expiring {@link #LEASE_TTL} after its node
 *       died. Its owner is {@code <node>#<process>}: two processes started with one node id never share a run. Next
 *       to it the key {@code run:active:<chat>} lists the running chats of the cluster.</li>
 *   <li>Event feed: the events of a run are appended, in seq order, to the stream {@code run:events:<chat>}, the
 *       streaming deltas to {@code run:deltas:<chat>}; {@code run:base:<chat>} is the id after which the current run
 *       begins (what a new subscriber replays). One subscription per chat and node serves every local subscriber.</li>
 *   <li>Signals to the node that runs the chat: cancel, steer (main agent or a sub-agent), approval answers.</li>
 *   <li>Copies other nodes read: the open approval dialogs ({@code run:approval:<chat>:<id>}) and the running
 *       sub-agents ({@code run:agents:<chat>}).</li>
 *   <li>Failover: {@code run:record:<chat>} says which node and process runs the chat, the message that started the
 *       run and the size of the log before it; it outlives the lease and goes when the run ends. {@code
 *       run:workspace:<chat>} is the step of the snapshot the workspace matched at the last boundary between tool
 *       calls. Every {@link #SCAN_EVERY} each node looks for records whose lease expired and whose node is not alive
 *       (or is a former process of this node): the node that takes the lease takes the run over
 *       ({@link Handlers#takeOver}) and leaves {@code run:taken:<chat>:<process>}, so the former process, if it
 *       was only cut from the backend, does not take the lease back and stops its run when it reaches the backend
 *       again ({@link Handlers#leaseLost}). Until then both may work on the chat.</li>
 * </ul>
 * The appends go through one queue per node, so the events of a chat reach the stream in the order they were
 * published, and the run lease is given up only after the last event of the run was appended (the next run, on any
 * node, continues the seqs).
 */
final class RunCluster implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RunCluster.class);

    static final Duration LEASE_TTL = Duration.ofSeconds(5);
    static final Duration RENEW_EVERY = Duration.ofMillis(1500);
    static final Duration EVENTS_RETENTION = Duration.ofHours(1);
    static final Duration DELTAS_RETENTION = Duration.ofMinutes(2);
    static final Duration BASE_RETENTION = Duration.ofDays(1);
    static final Duration AGENTS_RETENTION = Duration.ofDays(1);
    /** How long the record of a run, and the workspace step, are kept: a run that lasts longer cannot fail over. */
    static final Duration RECORD_RETENTION = Duration.ofDays(1);
    static final Duration SCAN_EVERY = Duration.ofSeconds(2);
    static final String CANCEL = "run.cancel";
    static final String STEER = "run.steer";
    static final String APPROVAL = "run.approval";
    private static final int APPEND_QUEUE = 50_000;
    private static final int MAX_LISTED = 100_000;
    private static final long LOG_EVERY_MILLIS = 60_000;

    /** What a signal asks of this node; implemented by {@link AgentService}. */
    interface Handlers {
        void cancel(String chatId, boolean kill);

        /** @param agentId a sub-agent label, or null for the main agent */
        void steer(String chatId, String agentId, String text, boolean steering);

        void resolve(String chatId, String approvalId, boolean approved, String edited, boolean remember,
                     boolean rememberDir);

        /** Another node holds the lease of a run of this node: this run must stop. */
        void leaseLost(String chatId, String holder);

        /**
         * This node took the lease of a run whose node died: continue it. The lease is held; throwing gives it up.
         */
        void takeOver(Orphan orphan);
    }

    /**
     * A run whose node died, taken over by this node.
     *
     * @param text         the message that started the run
     * @param start        the number of messages of the chat before that message
     * @param node         the node that ran it
     * @param snapshotStep the step of the snapshot the workspace matched at the run's last boundary; null: unknown
     */
    record Orphan(String chatId, String text, long start, String node, Long snapshotStep) {
    }

    /** What {@code run:record:<chat>} holds. */
    record RunRecord(String node, String instance, String text, long start) {
    }

    /** A subscriber of the feed of one chat on this node. */
    interface FeedListener {
        /** An event with a seq; may come twice (local and feed) or out of order. */
        void event(AgentEvent ev);

        /** A streaming delta of a run on another node. */
        void delta(AgentEvent ev);
    }

    /** What a new subscriber replays: the events of the current run after its seq, and the newest seq known. */
    record Replay(List<AgentEvent> events, long lastSeq) {
    }

    private final Cluster cluster;
    private final ObjectMapper mapper;
    private final Handlers handlers;
    /** The leases this process holds, each with the generation of the run that took it. */
    private final Map<String, Long> owned = new ConcurrentHashMap<>();
    private final AtomicLong generation = new AtomicLong();
    private final Map<String, Feed> feeds = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor appends;
    private final ScheduledExecutorService renewer;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final Map<String, Long> lastLogged = new ConcurrentHashMap<>();
    /** The records of the runs of this process, written again when the backend lost them. */
    private final Map<String, String> records = new ConcurrentHashMap<>();
    /** This process: a node restarted with the same id takes over the runs of its former process. */
    private final String instance = java.util.UUID.randomUUID().toString();
    /** The owner of the run leases of this process. */
    private final String owner;

    RunCluster(Cluster cluster, ObjectMapper mapper, Handlers handlers) {
        this.cluster = cluster;
        this.mapper = mapper;
        this.handlers = handlers;
        this.owner = cluster.nodeId() + "#" + instance;
        this.appends = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(APPEND_QUEUE),
                daemon("jllm-run-feed"));
        this.renewer = Executors.newSingleThreadScheduledExecutor(daemon("jllm-run-lease"));
        renewer.scheduleWithFixedDelay(this::renewAll, RENEW_EVERY.toMillis(), RENEW_EVERY.toMillis(),
                TimeUnit.MILLISECONDS);
        renewer.scheduleWithFixedDelay(this::scanOrphans, SCAN_EVERY.toMillis(), SCAN_EVERY.toMillis(),
                TimeUnit.MILLISECONDS);
        subscriptions.add(cluster.signals().subscribe(CANCEL, this::onCancel));
        subscriptions.add(cluster.signals().subscribe(STEER, this::onSteer));
        subscriptions.add(cluster.signals().subscribe(APPROVAL, this::onApproval));
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    String nodeId() {
        return cluster.nodeId();
    }

    // ── lease ─────────────────────────────────────────────────────────────────

    private static String lease(String chatId) {
        return "run:" + chatId;
    }

    private static String activeKey(String chatId) {
        return "run:active:" + chatId;
    }

    /**
     * Takes the run lease of the chat for this process (or keeps it, when this process holds it).
     *
     * @return false when another process holds it (another node, or another process with this node id)
     * @throws ClusterUnavailableException when the backend does not answer, or this process is not live: no run
     *                                     starts (fail closed)
     */
    boolean acquire(String chatId) {
        if (!cluster.live()) {
            throw new ClusterUnavailableException("This node is not live in the cluster: no run starts here", null);
        }
        if (!cluster.locks().acquire(lease(chatId), owner, LEASE_TTL)) return false;
        owned.put(chatId, generation.incrementAndGet());
        try {
            cluster.expiring().put(activeKey(chatId), nodeId(), LEASE_TTL);
        } catch (ClusterUnavailableException e) { // boundary: the next renewal writes it again
            logLimited("active", "Running chat {} not listed yet: {}", chatId, e.getMessage());
        }
        return true;
    }

    /**
     * Gives the lease up once the events queued before this call were appended, unless a later run of this node took
     * it again meanwhile. Never throws: a lease that cannot be released expires.
     */
    void release(String chatId) {
        Long gen = owned.get(chatId);
        if (gen == null) return;
        // must run even when the queue is full: a lease left in owned would be renewed for ever
        queue(true, () -> {
            if (!owned.remove(chatId, gen)) return;
            records.remove(chatId);
            try {
                // the record goes first: a record without its lease is a run to take over
                removeRecordIfMine(chatId);
                cluster.locks().release(lease(chatId), owner);
                cluster.expiring().remove(activeKey(chatId));
            } catch (ClusterUnavailableException e) { // boundary: it expires within the lease time
                logLimited("release", "Run lease of chat {} not released, it expires: {}", chatId, e.getMessage());
            }
        });
    }

    /**
     * The node that holds the run lease of the chat.
     *
     * @throws ClusterUnavailableException when the backend does not answer
     */
    Optional<String> owner(String chatId) {
        return cluster.locks().owner(lease(chatId)).map(RunCluster::nodeOf);
    }

    /** The node of a run lease's owner ({@code <node>#<process>}). */
    static String nodeOf(String owner) {
        int i = owner.lastIndexOf('#');
        return i < 0 ? owner : owner.substring(0, i);
    }

    /**
     * The node of the process, other than this one, that runs the chat; empty when none does or the backend does not
     * answer. A former process of this node (its lease has not expired yet) gives this node's id.
     */
    Optional<String> remoteOwner(String chatId) {
        try {
            return cluster.locks().owner(lease(chatId)).filter(o -> !o.equals(owner)).map(RunCluster::nodeOf);
        } catch (ClusterUnavailableException e) {
            logLimited("owner", "Owner of chat {} unknown: {}", chatId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The chats running on any node.
     *
     * @throws ClusterUnavailableException when the backend does not answer
     */
    Set<String> runningChats() {
        Set<String> out = new HashSet<>();
        String prefix = activeKey("");
        for (String k : cluster.expiring().keys(prefix, MAX_LISTED)) out.add(k.substring(prefix.length()));
        return out;
    }

    void renewAll() {
        for (var e : owned.entrySet()) {
            String chatId = e.getKey();
            try {
                boolean held = cluster.locks().renew(lease(chatId), owner, LEASE_TTL);
                // taken again when the backend lost it (a restart: the record goes back too), not when another node
                // took the run over meanwhile
                if (!held && !takenOver(chatId) && cluster.locks().acquire(lease(chatId), owner, LEASE_TTL)) {
                    held = true;
                    String record = records.get(chatId);
                    if (record != null) cluster.expiring().put(recordKey(chatId), record, RECORD_RETENTION);
                }
                if (!held) {
                    records.remove(chatId);
                    if (owned.remove(chatId, e.getValue())) {
                        handlers.leaseLost(chatId, owner(chatId).orElse("?"));
                    }
                    continue;
                }
                cluster.expiring().put(activeKey(chatId), nodeId(), LEASE_TTL);
            } catch (ClusterUnavailableException ex) { // boundary: the run goes on; the next renewal retries
                logLimited("renew", "Run lease of chat {} not renewed: {}", chatId, ex.getMessage());
            } catch (RuntimeException ex) { // boundary: the renewal of the other chats goes on
                log.warn("Run lease of chat {} not renewed", chatId, ex);
            }
        }
    }

    // ── failover ──────────────────────────────────────────────────────────────

    private static String recordKey(String chatId) {
        return "run:record:" + chatId;
    }

    private static String workspaceKey(String chatId) {
        return "run:workspace:" + chatId;
    }

    /** Left by the node that took over a run of process {@code instance}: that process must not take it back. */
    private static String takenKey(String chatId, String instance) {
        return "run:taken:" + chatId + ":" + instance;
    }

    /** Whether another node took over the run of the chat from this process (it was cut from the backend). */
    private boolean takenOver(String chatId) {
        return cluster.expiring().get(takenKey(chatId, instance)).isPresent();
    }

    /**
     * Records the run this node holds the lease of, so another node can take it over when this one dies. A new run
     * ({@code fresh}) also forgets the workspace step of the previous run: nothing is known of the workspace until the
     * first snapshot of this one (files may have been uploaded in between).
     *
     * @param start the number of messages of the chat before {@code text}
     * @throws ClusterUnavailableException when the backend does not answer: the run cannot fail over
     */
    void recordRun(String chatId, String text, long start, boolean fresh) {
        try {
            String v = mapper.writeValueAsString(new RunRecord(nodeId(), instance, text, start));
            records.put(chatId, v);
            if (fresh) cluster.expiring().remove(workspaceKey(chatId));
            cluster.expiring().put(recordKey(chatId), v, RECORD_RETENTION);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The workspace state at a boundary of a run of this node: the step of the snapshot it matches, or null when it
     * may differ from every snapshot. Never throws: unknown, a takeover leaves the workspace as it is.
     */
    void workspace(String chatId, Long step) {
        if (!owned.containsKey(chatId)) return; // a run whose lease was lost: the state is the other node's now
        try {
            if (step == null) cluster.expiring().remove(workspaceKey(chatId));
            else cluster.expiring().put(workspaceKey(chatId), Long.toString(step), RECORD_RETENTION);
        } catch (ClusterUnavailableException e) { // boundary: a takeover leaves the workspace as it is
            logLimited("workspace", "Workspace step of chat {} not shared: {}", chatId, e.getMessage());
        } catch (RuntimeException e) { // boundary: the run goes on
            log.warn("Workspace step of chat {} not shared", chatId, e);
        }
    }

    /** A run taken over that cannot go on (its chat is gone): its record and its lease go. */
    void abandon(String chatId) {
        try {
            cluster.expiring().remove(recordKey(chatId));
            cluster.expiring().remove(workspaceKey(chatId));
        } catch (ClusterUnavailableException e) { // boundary: the next scan finds it again
            logLimited("abandon", "Run record of chat {} not removed: {}", chatId, e.getMessage());
        }
        release(chatId);
    }

    private RunRecord readRecord(String raw) {
        try {
            return mapper.readValue(raw, RunRecord.class);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private void removeRecordIfMine(String chatId) {
        Optional<String> raw = cluster.expiring().get(recordKey(chatId));
        if (raw.isEmpty()) return;
        RunRecord r = readRecord(raw.get());
        if (r == null || (nodeId().equals(r.node()) && instance.equals(r.instance()))) {
            cluster.expiring().remove(recordKey(chatId));
        }
    }

    /**
     * Looks for runs whose node died: a record whose lease is free and whose node is not alive, or was a former
     * process of this node (a second live process with the same id is refused by the node liveness). The first node
     * to take the lease takes the run over; the stale copies of the dead node (open dialogs, sub-agents) go. A record
     * of this very process without its lease is left from a release that failed: it goes. A backend that does not
     * answer, or this process not live, skips the cycle.
     */
    void scanOrphans() {
        if (!cluster.live()) return;
        String prefix = recordKey("");
        List<String> keys;
        try {
            keys = cluster.expiring().keys(prefix, MAX_LISTED);
        } catch (ClusterUnavailableException e) { // boundary: the next scan retries
            logLimited("scan", "Runs to take over not looked for: {}", e.getMessage());
            return;
        } catch (RuntimeException e) { // boundary: the scheduler must keep running
            log.warn("Runs to take over not looked for", e);
            return;
        }
        for (String key : keys) {
            String chatId = key.substring(prefix.length());
            if (owned.containsKey(chatId)) continue;
            try {
                Optional<String> raw = cluster.expiring().get(key);
                if (raw.isEmpty() || owner(chatId).isPresent()) continue;
                RunRecord r = readRecord(raw.get());
                if (r == null) {
                    cluster.expiring().remove(key);
                    continue;
                }
                boolean me = nodeId().equals(r.node());
                if (me && instance.equals(r.instance())) {
                    cluster.expiring().remove(key);
                    continue;
                }
                if (!me && cluster.alive(r.node())) continue;
                if (!acquire(chatId)) continue; // another node took it
                Long step;
                try {
                    if (!raw.equals(cluster.expiring().get(key))) { // ended or taken over between the two reads
                        release(chatId);
                        continue;
                    }
                    step = cluster.expiring().get(workspaceKey(chatId)).map(Long::valueOf).orElse(null);
                    cluster.expiring().put(takenKey(chatId, r.instance()), nodeId(), RECORD_RETENTION);
                    cluster.expiring().removePrefix(approvalPrefix(chatId));
                    cluster.expiring().remove(agentsKey(chatId));
                } catch (RuntimeException e) { // boundary: the lease is given up; the next scan tries again
                    release(chatId);
                    throw e;
                }
                log.warn("Node {} stopped while running chat {}: this node takes the run over", r.node(), chatId);
                try {
                    handlers.takeOver(new Orphan(chatId, r.text(), r.start(), r.node(), step));
                } catch (RuntimeException e) { // boundary: not taken over; the record goes with the lease
                    log.error("Run of chat {} not taken over", chatId, e);
                    abandon(chatId);
                }
            } catch (ClusterUnavailableException e) { // boundary: the next scan retries
                logLimited("scan", "Runs to take over not looked for: {}", e.getMessage());
                return;
            } catch (RuntimeException e) { // boundary: the other records are looked at
                log.warn("Run record {} not looked at", key, e);
            }
        }
    }

    // ── event feed ────────────────────────────────────────────────────────────

    private static String eventsStream(String chatId) {
        return "run:events:" + chatId;
    }

    private static String deltasStream(String chatId) {
        return "run:deltas:" + chatId;
    }

    private static String baseKey(String chatId) {
        return "run:base:" + chatId;
    }

    /**
     * The newest seq of the chat's stream; 0 when it has none.
     *
     * @throws ClusterUnavailableException when the backend does not answer
     */
    long lastSeq(String chatId) {
        return cluster.events().last(eventsStream(chatId)).map(e -> parse(e.payload()).seq()).orElse(0L);
    }

    /** A new run begins after the events appended so far (queued: after this node's earlier events). */
    void markBase(String chatId) {
        queue(() -> {
            String id = cluster.events().last(eventsStream(chatId)).map(ClusterEvents.Event::id).orElse("0-0");
            cluster.expiring().put(baseKey(chatId), id, BASE_RETENTION);
        });
    }

    /** Appends a published event (queued, in order); a streaming delta (seq 0) goes to the deltas stream. */
    void append(String chatId, AgentEvent ev) {
        String payload = payload(ev);
        boolean delta = ev.seq() == 0;
        queue(() -> cluster.events().append(delta ? deltasStream(chatId) : eventsStream(chatId), payload,
                delta ? DELTAS_RETENTION : EVENTS_RETENTION));
    }

    private void queue(Runnable task) {
        queue(false, task);
    }

    /** @param mustRun run {@code task} on the calling thread when the queue does not take it (full or shut down) */
    private void queue(boolean mustRun, Runnable task) {
        Runnable guarded = () -> {
            try {
                task.run();
            } catch (ClusterUnavailableException e) { // boundary: degrades to the owner node's local buffer
                logLimited("append", "Run event not shared: {}", e.getMessage());
            } catch (RuntimeException e) { // boundary: the queue goes on
                log.warn("Run event not shared", e);
            }
        };
        try {
            appends.execute(guarded);
        } catch (RejectedExecutionException e) { // boundary: a backend too slow: the event stays on this node
            if (mustRun) guarded.run();
            else logLimited("queue", "Run event not shared: the queue of {} is full", "appends");
        }
    }

    /**
     * The events of the current run of the chat after {@code afterSeq}: everything after the base when
     * {@code afterSeq} is ahead of the newest seq (it comes from before the stream was emptied).
     *
     * @throws ClusterUnavailableException when the backend does not answer
     */
    Replay replay(String chatId, long afterSeq) {
        String stream = eventsStream(chatId);
        long last = lastSeq(chatId);
        String base = cluster.expiring().get(baseKey(chatId)).orElse(null);
        long from = afterSeq > last ? 0 : Math.max(0, afterSeq);
        List<AgentEvent> out = new ArrayList<>();
        for (ClusterEvents.Event e : cluster.events().read(stream, base, ClusterEvents.MAX_LENGTH)) {
            AgentEvent ev = parse(e.payload()).event();
            if (ev.seq() > from) out.add(ev);
        }
        return new Replay(out, last);
    }

    /**
     * Adds a subscriber of the chat's events from now on; the first one of this node opens the subscriptions of the
     * chat's streams, the last one to leave closes them.
     *
     * @throws ClusterUnavailableException when the backend does not answer
     */
    Subscription feed(String chatId, FeedListener listener) {
        Feed f;
        synchronized (feeds) {
            f = feeds.get(chatId);
            if (f == null) {
                f = new Feed(chatId);
                f.open();
                feeds.put(chatId, f);
            }
            f.listeners.add(listener);
        }
        Feed opened = f;
        return () -> {
            synchronized (feeds) {
                opened.listeners.remove(listener);
                if (opened.listeners.isEmpty() && feeds.remove(chatId, opened)) opened.close();
            }
        };
    }

    private final class Feed {
        final String chatId;
        final List<FeedListener> listeners = new CopyOnWriteArrayList<>();
        Subscription events;
        Subscription deltas;

        Feed(String chatId) {
            this.chatId = chatId;
        }

        void open() {
            events = cluster.events().subscribe(eventsStream(chatId), null, e -> {
                AgentEvent ev = parse(e.payload()).event();
                for (FeedListener l : listeners) l.event(ev);
            });
            try {
                deltas = cluster.events().subscribe(deltasStream(chatId), null, e -> {
                    Parsed p = parse(e.payload());
                    if (nodeId().equals(p.node())) return; // this node's subscribers had it directly
                    for (FeedListener l : listeners) l.delta(p.event());
                });
            } catch (ClusterUnavailableException ex) {
                events.close();
                throw ex;
            }
        }

        void close() {
            if (events != null) events.close();
            if (deltas != null) deltas.close();
        }
    }

    private record Parsed(long seq, AgentEvent event, String node) {
    }

    private String payload(AgentEvent ev) {
        ObjectNode n = mapper.createObjectNode().put("seq", ev.seq()).put("type", ev.type()).put("node", nodeId());
        n.set("data", ev.data());
        return n.toString();
    }

    private Parsed parse(String payload) {
        try {
            JsonNode n = mapper.readTree(payload);
            long seq = n.path("seq").asLong();
            JsonNode data = n.get("data");
            return new Parsed(seq, new AgentEvent(seq, n.path("type").asText(),
                    data == null || data.isNull() ? mapper.createObjectNode() : data), n.path("node").asText(""));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A run event of the cluster is not JSON", e);
        }
    }

    // ── approvals and sub-agents seen from other nodes ────────────────────────

    private static String approvalPrefix(String chatId) {
        return "run:approval:" + chatId + ":";
    }

    /** A dialog shown on this node: other nodes list it until it is answered or times out. */
    void shown(PendingApproval a, int timeoutSeconds) {
        try {
            cluster.expiring().put(approvalPrefix(a.chatId()) + a.id(), mapper.writeValueAsString(a),
                    Duration.ofSeconds(Math.max(1, timeoutSeconds) + 60L));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        } catch (ClusterUnavailableException e) { // boundary: answered on this node only
            logLimited("approval", "Approval {} not visible to other nodes: {}", a.id(), e.getMessage());
        }
    }

    void decided(PendingApproval a) {
        try {
            cluster.expiring().remove(approvalPrefix(a.chatId()) + a.id());
        } catch (ClusterUnavailableException e) { // boundary: it expires; an answer to it finds no dialog
            logLimited("approval", "Approval {} still listed on other nodes: {}", a.id(), e.getMessage());
        }
    }

    /**
     * The open dialogs of the chat, on whichever node.
     *
     * @throws ClusterUnavailableException when the backend does not answer
     */
    List<PendingApproval> pending(String chatId) {
        List<PendingApproval> out = new ArrayList<>();
        for (String k : cluster.expiring().keys(approvalPrefix(chatId), 1000)) {
            cluster.expiring().get(k).ifPresent(v -> {
                try {
                    out.add(mapper.readValue(v, PendingApproval.class));
                } catch (JsonProcessingException e) {
                    log.warn("Approval {} of the cluster is not readable: {}", k, e.getMessage());
                }
            });
        }
        return out;
    }

    /** @throws ClusterUnavailableException when the backend does not answer (an answer is not sent: fail closed) */
    boolean approvalOpen(String chatId, String approvalId) {
        return cluster.expiring().get(approvalPrefix(chatId) + approvalId).isPresent();
    }

    private static String agentsKey(String chatId) {
        return "run:agents:" + chatId;
    }

    void publishAgents(String chatId, List<ActiveSubAgent> agents) {
        try {
            if (agents.isEmpty()) cluster.expiring().remove(agentsKey(chatId));
            else cluster.expiring().put(agentsKey(chatId), mapper.writeValueAsString(agents), AGENTS_RETENTION);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        } catch (ClusterUnavailableException e) { // boundary: listed on this node only
            logLimited("agents", "Sub-agents of chat {} not visible to other nodes: {}", chatId, e.getMessage());
        }
    }

    /** @throws ClusterUnavailableException when the backend does not answer */
    List<ActiveSubAgent> agents(String chatId) {
        Optional<String> v = cluster.expiring().get(agentsKey(chatId));
        if (v.isEmpty()) return List.of();
        try {
            return List.of(mapper.readValue(v.get(), ActiveSubAgent[].class));
        } catch (JsonProcessingException e) {
            log.warn("Sub-agents of chat {} in the cluster are not readable: {}", chatId, e.getMessage());
            return List.of();
        }
    }

    // ── a deleted chat ────────────────────────────────────────────────────────

    /** How long {@link #forget} waits for the events queued before it. */
    static final Duration FORGET_WAIT = Duration.ofSeconds(30);

    /**
     * Removes everything the cluster keeps of a chat that is not running (it is being deleted): its streams, the base,
     * the run record, the workspace step, the open dialogs, the sub-agent copy and the takeover marks. Runs after the
     * events this node queued before the call, so no late append makes the streams again.
     *
     * @throws IllegalStateException       when a node still holds the run lease of the chat
     * @throws ClusterUnavailableException when the backend does not answer
     */
    void forget(String chatId) {
        java.util.concurrent.CompletableFuture<Void> done = new java.util.concurrent.CompletableFuture<>();
        Runnable task = () -> {
            try {
                Optional<String> holder = owner(chatId);
                if (holder.isPresent()) {
                    throw new IllegalStateException("chat " + chatId + " is still running on node " + holder.get());
                }
                cluster.events().delete(eventsStream(chatId));
                cluster.events().delete(deltasStream(chatId));
                cluster.expiring().remove(baseKey(chatId));
                cluster.expiring().remove(recordKey(chatId));
                cluster.expiring().remove(workspaceKey(chatId));
                cluster.expiring().remove(agentsKey(chatId));
                cluster.expiring().remove(activeKey(chatId));
                cluster.expiring().removePrefix(approvalPrefix(chatId));
                cluster.expiring().removePrefix(takenKey(chatId, ""));
                records.remove(chatId);
                done.complete(null);
            } catch (RuntimeException e) { // boundary: handed to the caller
                done.completeExceptionally(e);
            }
        };
        try {
            appends.execute(task);
        } catch (RejectedExecutionException e) { // the queue is full or closed: done here, after what was sent
            task.run();
        }
        try {
            done.get(FORGET_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            throw new IllegalStateException(e.getCause());
        } catch (java.util.concurrent.TimeoutException e) {
            throw new ClusterUnavailableException("the run events of chat " + chatId + " were not all sent in "
                    + FORGET_WAIT.toSeconds() + " s", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClusterUnavailableException("interrupted while forgetting chat " + chatId, e);
        }
    }

    // ── signals ───────────────────────────────────────────────────────────────

    /** @throws ClusterUnavailableException when the backend does not answer */
    void sendCancel(String chatId, boolean kill) {
        cluster.signals().publish(CANCEL, mapper.createObjectNode().put("chat", chatId).put("kill", kill).toString());
    }

    /**
     * @param to the node that runs the chat: only it acts (and starts a run when the one in progress just ended)
     * @throws ClusterUnavailableException when the backend does not answer
     */
    void sendSteer(String to, String chatId, String agentId, String text, boolean steering) {
        cluster.signals().publish(STEER, mapper.createObjectNode().put("to", to).put("chat", chatId)
                .put("agent", agentId).put("text", text).put("steering", steering).toString());
    }

    /** @throws ClusterUnavailableException when the backend does not answer */
    void sendApproval(String chatId, String approvalId, boolean approved, String edited, boolean remember,
                      boolean rememberDir) {
        cluster.signals().publish(APPROVAL, mapper.createObjectNode().put("chat", chatId).put("id", approvalId)
                .put("approved", approved).put("edited", edited).put("remember", remember)
                .put("rememberDir", rememberDir).toString());
    }

    private JsonNode body(ClusterSignals.Signal s) {
        try {
            return mapper.readTree(s.payload());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Signal " + s.topic() + " is not JSON", e);
        }
    }

    private void onCancel(ClusterSignals.Signal s) {
        JsonNode b = body(s);
        handlers.cancel(b.path("chat").asText(), b.path("kill").asBoolean());
    }

    private void onSteer(ClusterSignals.Signal s) {
        JsonNode b = body(s);
        if (!nodeId().equals(b.path("to").asText())) return;
        String agent = b.path("agent").isTextual() ? b.path("agent").asText() : null;
        handlers.steer(b.path("chat").asText(), agent, b.path("text").asText(), b.path("steering").asBoolean());
    }

    private void onApproval(ClusterSignals.Signal s) {
        JsonNode b = body(s);
        handlers.resolve(b.path("chat").asText(), b.path("id").asText(), b.path("approved").asBoolean(),
                b.path("edited").isTextual() ? b.path("edited").asText() : null, b.path("remember").asBoolean(),
                b.path("rememberDir").asBoolean());
    }

    private void logLimited(String key, String format, Object... args) {
        long now = System.currentTimeMillis();
        Long last = lastLogged.get(key);
        if (last != null && now - last < LOG_EVERY_MILLIS) return;
        lastLogged.put(key, now);
        log.warn(format, args);
    }

    /**
     * Stops renewing, gives up the leases after the queued events (bounded wait), closes the subscriptions. The records
     * of the runs still going stay: once this node is no longer alive another node takes them over. The runs are not
     * stopped here.
     */
    @Override
    public void close() {
        renewer.shutdownNow();
        for (String chatId : List.copyOf(owned.keySet())) {
            Long gen = owned.get(chatId);
            if (gen == null) continue;
            queue(true, () -> {
                if (!owned.remove(chatId, gen)) return;
                records.remove(chatId);
                cluster.locks().release(lease(chatId), owner);
                cluster.expiring().remove(activeKey(chatId));
            });
        }
        appends.shutdown();
        try {
            appends.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        subscriptions.forEach(Subscription::close);
        synchronized (feeds) {
            feeds.values().forEach(Feed::close);
            feeds.clear();
        }
    }
}
