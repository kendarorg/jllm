package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.LoginSessionRepository;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserLifecycle;
import org.kendar.llm.harness.identity.UserLifecycle.Phase;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.plugin.PluginStorage;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.web.commons.auth.LoginThrottle;
import org.kendar.llm.web.commons.limits.RateLimits;
import org.kendar.llm.web.commons.users.Permissions;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The web host's share of the user clean-up and export ({@link UserLifecycle}): sessions and runs first, then chats with
 * their history, uploaded files and workspaces, skills, instructions, plugin storage, tokens and sign-in locks, and the
 * user row (with its settings) last. Other parts attach their own steps (sandbox, spend, LiteLLM key, flow runs, rate
 * limits). Not deleted: audit records and settings backups (see the privacy notice).
 */
public final class UserDataSteps {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    /** Internal harness data of a chat dir: the history is exported as the chat, not as a file. */
    private static final String HIDDEN_DIR = ".jllm";

    private UserDataSteps() {
    }

    /** Registers the steps and the export sections on the lifecycle. */
    public static void register(UserLifecycle lifecycle, AgentHarness harness, UserRepository users, SkillRepository skills,
                                Permissions permissions, LoginSessionRepository sessions, LoginThrottle throttle) {
        // ---- revoke: nothing new is written while the data goes
        lifecycle.register("sessions", Phase.REVOKE, id -> sessions.revokeUser(id, null));
        lifecycle.register("runs", Phase.REVOKE, id -> stopRuns(harness, id, RUNS_STOP_WAIT));

        // ---- data
        lifecycle.register("chats", id -> {
            // history, sub-agent runs and uploaded files live with the chat; the run state the cluster keeps (stopped
            // with an error while its backend is down, before anything of the chat goes, so a retry finds the chat);
            // the workspace (the sandbox looks up the chat's owner to find the container), then the chat itself
            for (ChatSessionData c : harness.sessions().list(id)) {
                harness.forgetRunState(c.chatId());
                harness.sandbox().deleteWorkDir(c.chatId());
                harness.deleteChat(c.chatId());
            }
        });
        lifecycle.register("skills", skills::deleteAllOwn);
        lifecycle.register("instructions", id -> permissions.instructionRepository()
                .deleteOwned(InstructionRepository.Scope.USER, id));
        lifecycle.register("plugin-storage", id -> {
            if (PluginStorage.GLOBAL.equals(id)) throw new IllegalStateException("The id is the shared plugin area: not removed");
            harness.services().lookup(PluginStorages.class).ifPresent(s -> s.deleteOwner(id));
        });
        lifecycle.register("tokens", harness.auth()::forgetUser); // OAuth tokens, per-user provider keys, MCP sessions
        lifecycle.register("sign-in-locks", throttle::resetUser);

        // ---- the user row last (it holds the per-user settings)
        lifecycle.register("user", Phase.ACCOUNT, users::delete);

        // ---- export
        lifecycle.registerExport("profile", (id, sink) -> {
            User u = users.find(id).orElseThrow(() -> new IllegalStateException("Unknown user " + id));
            ObjectNode n = MAPPER.createObjectNode();
            n.put("id", u.id()).put("name", u.name()).put("role", u.role()).put("email", u.email())
                    .put("external", u.external()).put("expiresAt", u.expiresAt() == null ? null : u.expiresAt().toString());
            n.set("disabledTools", MAPPER.valueToTree(u.disabledTools()));
            n.set("disabledSkills", MAPPER.valueToTree(u.disabledSkills()));
            // credentials are references to environment variables, never values; no password hash
            n.set("credentials", MAPPER.valueToTree(u.credentials()));
            sink.json("user.json", n);
            sink.json("settings.json", u.settings() == null || u.settings().isBlank() ? MAPPER.createObjectNode() : parse(u.settings()));
        });
        lifecycle.registerExport("chats", (id, sink) -> {
            for (ChatSessionData c : harness.sessions().list(id)) {
                ObjectNode n = MAPPER.createObjectNode();
                n.put("chatId", c.chatId()).put("title", c.title()).put("agent", c.agentId()).put("mode", c.mode())
                        .put("createdAt", String.valueOf(c.createdAt())).put("updatedAt", String.valueOf(c.updatedAt()))
                        .put("messageCount", c.messageCount()).put("costUsd", c.costUsd());
                sink.json(c.chatId() + "/chat.json", n);
                ChatSessionData full = harness.sessions().find(c.chatId()).orElse(c); // the list may not carry the log
                sink.bytes(c.chatId() + "/messages.jsonl", harness.sessions().toJsonLines(
                        harness.sessions().messages(full)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        lifecycle.registerExport("files", (id, sink) -> {
            for (ChatSessionData c : harness.sessions().list(id)) {
                Path root = harness.sandbox().workDir(c.chatId()).toAbsolutePath().normalize();
                if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) continue;
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                        boolean skip = a.isOther() || Files.isSymbolicLink(d)
                                || (d.getParent() != null && d.getParent().equals(root) && d.getFileName().toString().equals(HIDDEN_DIR));
                        return skip ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                        if (a.isRegularFile() && !Files.isSymbolicLink(f)) {
                            sink.file(c.chatId() + "/" + root.relativize(f).toString().replace('\\', '/'), f);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
        });
        lifecycle.registerExport("skills", (id, sink) -> {
            for (SkillRepository.Skill s : skills.own(id)) {
                sink.bytes(s.name() + "/SKILL.md", ("---\ndescription: " + s.description() + "\n---\n" + s.content())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        lifecycle.registerExport("instructions", (id, sink) -> {
            for (var i : permissions.instructionRepository().list(InstructionRepository.Scope.USER, id)) {
                sink.bytes(i.name() + ".md", i.content().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        lifecycle.registerExport("plugin-storage", (id, sink) -> {
            var storages = harness.services().lookup(PluginStorages.class);
            if (storages.isEmpty()) return;
            for (PluginStorages.Doc d : storages.get().documentsOf(id)) {
                sink.json(d.plugin() + "/" + d.collection() + "/" + d.id() + ".json", d.doc());
            }
        });
        lifecycle.registerExport("tokens", (id, sink) -> {
            // names only (what is connected): the secrets are not handed out
            Map<String, Object> m = new LinkedHashMap<>();
            List<String> names = harness.auth().tokenStore().names(id);
            m.put("connected", names);
            sink.json("connections.json", m);
        });
    }

    /** How long the {@code runs} step waits for the cancelled runs of a user to end, on every node. */
    static final java.time.Duration RUNS_STOP_WAIT = java.time.Duration.ofSeconds(30);

    /**
     * Cancels the user's runs, on whichever node, and waits until none is left: a run that is still ending would
     * write to the chat, its events and its workspace while the data goes.
     *
     * @throws IllegalStateException when a run is still going after {@code wait} (the delete stops there and can be
     *                               retried)
     */
    static void stopRuns(AgentHarness harness, String userId, java.time.Duration wait) {
        List<String> chats = harness.sessions().list(userId).stream().map(ChatSessionData::chatId).toList();
        for (String c : chats) {
            if (harness.isRunning(c)) harness.cancel(c, true);
        }
        long end = System.nanoTime() + wait.toNanos();
        while (true) {
            List<String> running = chats.stream().filter(harness::isRunning).toList();
            if (running.isEmpty()) return;
            if (System.nanoTime() > end) {
                throw new IllegalStateException("runs still ending after " + wait.toSeconds() + " s: " + running);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while the runs end", e);
            }
        }
    }

    private static JsonNode parse(String json) throws IOException {
        return MAPPER.readTree(json);
    }

    /** Step for the rate-limit counters of the user (kept in memory, per node). */
    public static void registerRateLimits(UserLifecycle lifecycle, RateLimits limits) {
        lifecycle.register("rate-limits", limits::forgetUser);
    }
}
