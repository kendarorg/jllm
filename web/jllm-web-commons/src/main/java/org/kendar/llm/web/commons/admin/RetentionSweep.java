package org.kendar.llm.web.commons.admin;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.session.ChatSessionData;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The retention sweep of idle data ({@code jllm.retention.idleChatDays}, {@code jllm.retention.idleWorkspaceDays}; 0 =
 * off, the default), once a day:
 * <ul>
 *   <li>a chat that was not updated for {@code idleChatDays} days is deleted with its workspace (history, sub-agent runs,
 *       uploaded files, files); audit {@code retention.chat.delete};</li>
 *   <li>a workspace (the files of a chat) that was not touched for {@code idleWorkspaceDays} days, by a file change or
 *       by the chat itself, is emptied and the chat stays; audit {@code retention.workspace.wipe}.</li>
 * </ul>
 * A chat with a run in progress, on any node, is never touched. Sandbox containers and their backups are the sandbox
 * {@code cleanup} policy's, and the account expiry is {@link UserExpirySweep}. A failing item is logged and retried
 * the next day. Every node schedules it; one node per day sweeps ({@link org.kendar.llm.cluster.Cluster#runAsLeader}).
 * The workspace wipe looks at the work directories of the sweeping node: the docker sandboxes keep no files there (their
 * workspaces are in the containers and the snapshot store), and the chats of the {@code shared-local} sandbox stay on
 * one node anyway (sticky routing).
 */
public final class RetentionSweep implements AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RetentionSweep.class);
    /** Entries looked at per workspace when finding its newest file: a huge tree counts as busy. */
    private static final int MAX_ENTRIES = 200_000;

    /** What one sweep did. */
    public record Result(List<String> chats, List<String> workspaces) {
    }

    private final AgentHarness harness;
    private final Clock clock;
    private final int idleChatDays;
    private final int idleWorkspaceDays;
    private final org.kendar.llm.cluster.Cluster cluster;
    private ScheduledExecutorService scheduler;

    public RetentionSweep(AgentHarness harness, Clock clock, int idleChatDays, int idleWorkspaceDays,
                          org.kendar.llm.cluster.Cluster cluster) {
        if (idleChatDays < 0 || idleWorkspaceDays < 0) {
            throw new IllegalArgumentException("jllm.retention.idleChatDays and idleWorkspaceDays must not be negative");
        }
        this.harness = harness;
        this.clock = clock;
        this.idleChatDays = idleChatDays;
        this.idleWorkspaceDays = idleWorkspaceDays;
        this.cluster = cluster;
    }

    public boolean enabled() {
        return idleChatDays > 0 || idleWorkspaceDays > 0;
    }

    /** Starts the daily sweep (the first one after {@code initialDelayMinutes}); nothing when both are off. */
    public synchronized RetentionSweep start(long initialDelayMinutes) {
        if (!enabled() || scheduler != null) return this;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "jllm-retention-sweep");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::sweepQuietly, Math.max(0, initialDelayMinutes), TimeUnit.DAYS.toMinutes(1),
                TimeUnit.MINUTES);
        log.info("Retention sweep on: idle chats {} days, idle workspaces {} days (0 = off)", idleChatDays, idleWorkspaceDays);
        return this;
    }

    /** How long the node that swept keeps the turn: the other nodes, a day apart as well, skip the same day. */
    static final Duration LEADER_HOLD = Duration.ofHours(23);

    void sweepQuietly() {
        try {
            cluster.runAsLeader("retention", LEADER_HOLD, () -> sweep(clock.instant()));
        } catch (RuntimeException e) { // boundary: the schedule goes on
            log.warn("Retention sweep failed: {}", e.toString());
        }
    }

    /** One sweep as of {@code now}. */
    public Result sweep(Instant now) {
        List<String> chats = new java.util.ArrayList<>();
        List<String> workspaces = new java.util.ArrayList<>();
        if (!enabled()) return new Result(chats, workspaces);
        Instant chatCut = idleChatDays > 0 ? now.minus(Duration.ofDays(idleChatDays)) : null;
        Instant wsCut = idleWorkspaceDays > 0 ? now.minus(Duration.ofDays(idleWorkspaceDays)) : null;
        java.util.Set<String> running = harness.runningChats();
        for (ChatSessionData c : harness.sessions().list()) {
            String id = c.chatId();
            try {
                if (running.contains(id)) continue;
                Instant updated = c.updatedAt() == null ? c.createdAt() : c.updatedAt();
                if (chatCut != null && updated != null && updated.isBefore(chatCut)) {
                    if (harness.isRunning(id)) continue; // started since the list was read
                    harness.sandbox().deleteWorkDir(id);
                    harness.deleteChat(id);
                    chats.add(id);
                    AdminAudit.emit(harness, "system", "retention.chat.delete", id,
                            "owner " + c.principal() + ", idle since " + updated + " (limit " + idleChatDays + " days)");
                    continue;
                }
                if (wsCut != null && !harness.sandbox().sharedWorkDir()) { // a shared dir is the project, not a chat's
                    Path dir = harness.sandbox().workDir(id);
                    Instant newest = dir == null ? null : newest(dir);
                    if (newest == null) continue; // no workspace, or it is empty
                    Instant last = updated != null && updated.isAfter(newest) ? updated : newest;
                    if (last.isBefore(wsCut) && !harness.isRunning(id)) {
                        harness.sandbox().deleteWorkDir(id);
                        workspaces.add(id);
                        AdminAudit.emit(harness, "system", "retention.workspace.wipe", id,
                                "owner " + c.principal() + ", idle since " + last + " (limit " + idleWorkspaceDays + " days)");
                    }
                }
            } catch (RuntimeException e) { // boundary: one chat must not stop the others; the next sweep retries
                log.warn("Retention: chat {} not processed: {}", id, e.toString());
            }
        }
        if (!chats.isEmpty() || !workspaces.isEmpty()) {
            log.info("Retention sweep: {} idle chats deleted, {} idle workspaces wiped", chats.size(), workspaces.size());
        }
        return new Result(chats, workspaces);
    }

    /** The newest modification time of any file under the directory; null when it holds no file. */
    static Instant newest(Path root) {
        Path dir = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return null;
        long[] newest = {Long.MIN_VALUE};
        int[] seen = {0};
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    newest[0] = Math.max(newest[0], a.lastModifiedTime().toMillis());
                    return ++seen[0] > MAX_ENTRIES ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return Instant.now(); // unreadable: counts as in use, never wiped on a guess
        }
        if (seen[0] > MAX_ENTRIES) return Instant.now();
        return newest[0] == Long.MIN_VALUE ? null : Instant.ofEpochMilli(newest[0]);
    }

    @Override
    public synchronized void close() {
        if (scheduler != null) scheduler.shutdownNow();
    }
}
