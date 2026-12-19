package org.kendar.llm.harness.session;

import org.kendar.llm.harness.error.HarnessFailure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.util.Uuids;

import java.util.*;

/** Session rows are scoped strictly by chatId; nothing here reads across chats. */
public class ChatSessionService {

    private final ChatSessionStore store;
    private final String agentId;
    private final ObjectMapper mapper;
    /** The policy of a chat's user: which modes it may select. Every mode until the harness sets the identity. */
    private volatile java.util.function.Function<String, org.kendar.llm.harness.auth.UserPolicy> policies =
            id -> org.kendar.llm.harness.auth.UserPolicy.ALL;

    /** The mode a role may not select. */
    public static final class ModeNotAllowedException extends IllegalArgumentException implements HarnessFailure {
        public ModeNotAllowedException(PermissionMode mode, org.kendar.llm.harness.auth.UserPolicy policy) {
            super("Mode " + mode.name().toLowerCase(Locale.ROOT) + " is not allowed for this user's role (allowed: "
                    + java.util.Arrays.stream(PermissionMode.values()).filter(policy::allowsMode)
                    .map(m -> m.name().toLowerCase(Locale.ROOT)).collect(java.util.stream.Collectors.joining(", "))
                    + ")");
        }
    }

    public ChatSessionService(ChatSessionStore store, String agentId, ObjectMapper mapper) {
        this.store = store;
        this.agentId = agentId;
        this.mapper = mapper;
    }

    /** Every chat gets its own agent instance id: {@code <configured agent id>-<uuid>}; it also names the scratch dir. */
    public ChatSessionData create(String title) {
        return create(title, null);
    }

    /** @param principal id of the user the chat belongs to, or null for single-user use */
    public ChatSessionData create(String title, String principal) {
        return store.save(ChatSessionData.create(Uuids.v7String(), agentId + "-" + Uuids.v7String(),
                title == null || title.isBlank() ? "New chat" : title, principal));
    }

    /** Stores a chat as it was taken from a backup (log included), replacing a chat of the same id. */
    public synchronized ChatSessionData restore(ChatSessionData chat) {
        for (int attempt = 0; ; attempt++) {
            long at = store.find(chat.chatId()).map(ChatSessionData::version).orElse(0L);
            try {
                return store.save(chat.withVersion(at));
            } catch (ChatSaveConflictException e) {
                if (attempt >= SAVE_RETRIES) throw e;
            }
        }
    }

    /** The principal id the chat was created for, or null. */
    public String principal(String chatId) {
        return get(chatId).principal();
    }

    public Optional<ChatSessionData> find(String chatId) {
        return store.find(chatId);
    }

    public ChatSessionData get(String chatId) {
        return store.find(chatId).orElseThrow(() -> new IllegalArgumentException("Unknown chat " + chatId));
    }

    /** A chat by full id or unique id prefix. @throws IllegalArgumentException when unknown or ambiguous */
    public ChatSessionData resolve(String idOrPrefix) {
        return resolve(idOrPrefix, null);
    }

    /**
     * As {@link #resolve(String)}, among the chats of {@code owner} only; a null owner sees every chat (admin, CLI).
     * A chat of another owner answers "Unknown chat", as if it did not exist.
     */
    public ChatSessionData resolve(String idOrPrefix, String owner) {
        String p = idOrPrefix == null ? "" : idOrPrefix.strip();
        Optional<ChatSessionData> exact = p.isEmpty() ? Optional.empty() : store.find(p).filter(c -> owns(owner, c));
        if (exact.isPresent()) return exact.get();
        List<ChatSessionData> hits = p.isEmpty() ? List.of()
                : list(owner).stream().filter(c -> c.chatId().startsWith(p)).toList();
        if (hits.isEmpty()) throw new IllegalArgumentException("Unknown chat " + idOrPrefix);
        if (hits.size() > 1) throw new IllegalArgumentException("Ambiguous chat id prefix " + idOrPrefix);
        return get(hits.get(0).chatId());
    }

    public List<ChatSessionData> list() {
        return store.list(ChatVisibility.everything());
    }

    /** The chats of {@code owner}; null = every chat (admin, CLI). The store filters. */
    public List<ChatSessionData> list(String owner) {
        return store.list(owner == null ? ChatVisibility.everything() : ChatVisibility.ownedBy(owner));
    }

    /** The chats {@code visibility} admits; the store filters. */
    public List<ChatSessionData> list(ChatVisibility visibility) {
        return store.list(visibility);
    }

    /** True when {@code owner} may see the chat: a null owner sees everything, anyone else only their own chats. */
    public static boolean owns(String owner, ChatSessionData chat) {
        return owner == null || owner.equals(chat.principal());
    }

    private final List<java.util.function.Consumer<String>> deleteListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Called with the chat id after every {@link #delete}, whatever the path (REST, /chats, retention). */
    public void onDelete(java.util.function.Consumer<String> listener) {
        deleteListeners.add(listener);
    }

    public void delete(String chatId) {
        store.delete(chatId);
        for (var l : deleteListeners) {
            try {
                l.accept(chatId);
            } catch (RuntimeException e) { // boundary: cleanup after a delete is best effort
                org.slf4j.LoggerFactory.getLogger(ChatSessionService.class)
                        .warn("Cleanup of deleted chat {} failed: {}", chatId, e.toString());
            }
        }
    }

    /** Deterministic and independent of conversation content, so it is always a cache hit. */
    public String pinnedPrefix(ChatSessionData s) {
        return "chatId=" + s.chatId() + "; agentId=" + s.agentId();
    }

    /** The log is stored as JSON lines: one message per line. */
    public ArrayNode messages(ChatSessionData s) {
        try {
            String raw = s.messagesJson();
            ArrayNode out = mapper.createArrayNode();
            if (raw == null || raw.isBlank()) return out;
            for (String line : raw.split("\n")) {
                if (!line.isBlank() && !ChatSessionData.isReference(line)) out.add(mapper.readTree(line));
            }
            return out;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt message log for chat " + s.chatId(), e);
        }
    }

    /** Chats whose log this process must not write: another node took their run over (see {@link #fence}). */
    private final Set<String> fenced = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Another node took over the run this process still has of the chat (this one was cut from the cluster): until
     * {@link #unfence}, {@link #saveMessages} leaves the log alone, so the stale run does not overwrite what the other
     * node wrote.
     */
    public void fence(String chatId) {
        fenced.add(chatId);
    }

    /** The stale run of the chat ended: the log is written again. */
    public void unfence(String chatId) {
        fenced.remove(chatId);
    }

    public synchronized void saveMessages(String chatId, ArrayNode messages) {
        saveMessages(chatId, messages, List.of());
    }

    /**
     * Saves the context messages and keeps the reference lines ({@code {"ignore":true,"replaces":<tool_use id>,...}})
     * of the log: each one stays right after the message holding the tool result it replaces, and is dropped when
     * that message is gone (compaction, /clear). {@code newReferences} are added to the existing ones.
     */
    public synchronized void saveMessages(String chatId, ArrayNode messages, List<? extends JsonNode> newReferences) {
        if (fenced.contains(chatId)) {
            org.slf4j.LoggerFactory.getLogger(ChatSessionService.class)
                    .warn("Messages of chat {} not saved: another server runs the chat now", chatId);
            return;
        }
        for (int attempt = 0; ; attempt++) {
            ChatSessionData current = get(chatId);
            String base = runLogs.get(chatId);
            if (base != null && !base.equals(digest(current.messagesJson()))) {
                org.slf4j.LoggerFactory.getLogger(ChatSessionService.class).error("Messages of chat {} not saved: "
                        + "another writer changed the log during this run (another server took the run over)", chatId);
                throw new ChatSaveConflictException(chatId, "The messages of this run were not saved: the chat was "
                        + "changed by another server while the run was going on (another server took the run over)");
            }
            String text = logText(current, messages, newReferences);
            try {
                store.save(current.withMessagesJson(text));
            } catch (ChatSaveConflictException e) { // another writer saved between the read and the save
                if (attempt >= SAVE_RETRIES) throw e;
                continue;
            }
            runLogs.computeIfPresent(chatId, (id, old) -> digest(text));
            return;
        }
    }

    /** Per chat with a run in this process ({@link #runMessages}): digest of the log the run last read or wrote. */
    private final Map<String, String> runLogs = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The messages of a chat a run starts from ({@code s} as just read). Until {@link #endRun}, {@link #saveMessages}
     * refuses with {@link ChatSaveConflictException} to write a log that another writer changed since the run read or
     * last wrote it: a run left on a node cut off from the cluster, whose run another node took over, does not
     * overwrite the history the other node saved.
     */
    public synchronized ArrayNode runMessages(ChatSessionData s) {
        runLogs.put(s.chatId(), digest(s.messagesJson()));
        return messages(s);
    }

    /** The run of the chat in this process ended: {@link #saveMessages} no longer checks the log it started from. */
    public synchronized void endRun(String chatId) {
        runLogs.remove(chatId);
    }

    private static String digest(String log) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((log == null ? "" : log).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** The log to store: {@code messages}, each tool result followed by the reference line that replaces it. */
    private String logText(ChatSessionData current, ArrayNode messages, List<? extends JsonNode> newReferences) {
        Map<String, JsonNode> refs = new LinkedHashMap<>();
        for (JsonNode r : references(current)) refs.put(r.path("replaces").asText(), r);
        for (JsonNode r : newReferences) refs.put(r.path("replaces").asText(), r);
        if (refs.isEmpty()) return toJsonLines(messages);
        try {
            StringBuilder sb = new StringBuilder();
            for (JsonNode m : messages) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(mapper.writeValueAsString(m));
                if (!m.path("content").isArray()) continue;
                for (JsonNode block : m.path("content")) {
                    if (!"tool_result".equals(block.path("type").asText())) continue;
                    JsonNode ref = refs.get(block.path("tool_use_id").asText());
                    if (ref != null) sb.append('\n').append(mapper.writeValueAsString(ref));
                }
            }
            return sb.toString();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize messages", e);
        }
    }

    /** The reference lines of the log (originals of rewritten tool calls), for the UI and for audit. */
    public List<JsonNode> references(String chatId) {
        return references(get(chatId));
    }

    private List<JsonNode> references(ChatSessionData s) {
        List<JsonNode> out = new ArrayList<>();
        String raw = s.messagesJson();
        if (raw == null || raw.isBlank()) return out;
        try {
            for (String line : raw.split("\n")) {
                if (!line.isBlank() && ChatSessionData.isReference(line)) out.add(mapper.readTree(line));
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Corrupt message log for chat " + s.chatId(), e);
        }
        return out;
    }

    public synchronized void addQualifierUsage(String chatId, Usage u) {
        update(chatId, c -> c.withQualifierUsageAdded(u.inputTokens(), u.outputTokens()));
    }

    /** One message per line. */
    public String toJsonLines(Iterable<JsonNode> messages) {
        try {
            StringBuilder sb = new StringBuilder();
            for (JsonNode m : messages) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(mapper.writeValueAsString(m));
            }
            return sb.toString();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize messages", e);
        }
    }

    public synchronized void addUsage(String chatId, Usage u) {
        update(chatId, c -> c.withUsageAdded(u));
    }

    /** Where {@link #setMode} asks which modes the chat's user may select. */
    public void policies(java.util.function.Function<String, org.kendar.llm.harness.auth.UserPolicy> policies) {
        this.policies = policies;
    }

    /** @throws ModeNotAllowedException when the user's role does not allow the mode */
    public synchronized void setMode(String chatId, PermissionMode mode) {
        var policy = policies.apply(chatId);
        if (!policy.allowsMode(mode)) throw new ModeNotAllowedException(mode, policy);
        update(chatId, c -> c.withMode(mode.name()));
    }

    private static final String ALL_GROUPS = "*";

    /** True once the tool set of this chat has been fixed (possibly to "all tools"). */
    public boolean hasToolGroups(String chatId) {
        return get(chatId).toolGroups() != null;
    }

    /** The groups fixed for this chat, or null for "all tools". Only meaningful after {@link #hasToolGroups}. */
    public Set<String> toolGroups(String chatId) {
        String raw = get(chatId).toolGroups();
        if (raw == null || ALL_GROUPS.equals(raw)) return null;
        return new TreeSet<>(Arrays.asList(raw.split(",")));
    }

    /** @param groups null = all tools */
    public synchronized void setToolGroups(String chatId, Set<String> groups) {
        String v = groups == null ? ALL_GROUPS : String.join(",", new TreeSet<>(groups));
        update(chatId, c -> c.withToolGroups(v));
    }

    /** Grows the fixed tool set; a no-op when the chat already offers every tool. */
    public synchronized void addToolGroups(String chatId, Collection<String> groups) {
        Set<String> current = toolGroups(chatId);
        if (current == null) return;
        current.addAll(groups);
        setToolGroups(chatId, current);
    }

    /** The per-chat tool set (web callers), or null when the chat uses the global set. */
    public ChatToolSet chatToolSet(String chatId) {
        return store.find(chatId).map(c -> ChatToolSet.parse(c.chatTools())).orElse(null);
    }

    public synchronized void setChatToolSet(String chatId, ChatToolSet set) {
        String v = set == null ? null : set.toJson();
        update(chatId, c -> c.withChatTools(v));
    }

    /** Stores {@code captured} unless the chat already has a set; returns the chat's set. */
    public synchronized ChatToolSet captureChatToolSet(String chatId, java.util.function.Supplier<ChatToolSet> captured) {
        ChatToolSet current = chatToolSet(chatId);
        if (current != null) return current;
        ChatToolSet s = captured.get();
        setChatToolSet(chatId, s);
        return s;
    }

    /**
     * True when the chat's own tool set lets the model see and call the tool; always true without one. Meant for the
     * agent loop, when it builds the tools of a chat and again at dispatch.
     */
    public boolean chatAllowsTool(String chatId, String toolName) {
        ChatToolSet s = chatToolSet(chatId);
        boolean optIn = optInTools.contains(toolName);
        if (s == null) return !optIn || optInOn.contains(toolName);
        return s.allowsTool(toolName) && (!optIn || s.isOn(ChatToolSet.Kind.TOOL, toolName));
    }

    private final Set<String> optInTools = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<String> optInOn = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The tools that are off until a person turns them on ({@link org.kendar.llm.harness.tools.HarnessTool#enabledByDefault()}):
     * a chat with its own tool set needs them on in that set, any other chat needs them turned on for the whole
     * harness with {@link #setOptInEnabled}.
     */
    public void optInTools(java.util.Collection<String> names) {
        optInTools.clear();
        optInTools.addAll(names);
        optInOn.retainAll(optInTools);
    }

    /** True for a tool registered with {@link #optInTools}. */
    public boolean isOptIn(String toolName) {
        return optInTools.contains(toolName);
    }

    /** Turns an opt-in tool on or off for the chats without a tool set of their own (the CLI's {@code /tools}). */
    public void setOptInEnabled(String toolName, boolean on) {
        if (!optInTools.contains(toolName)) return;
        if (on) optInOn.add(toolName);
        else optInOn.remove(toolName);
    }

    /** Whether the tool is on for the chats without a tool set of their own; true for a tool that is not opt-in. */
    public boolean optInEnabled(String toolName) {
        return !optInTools.contains(toolName) || optInOn.contains(toolName);
    }

    /** As {@link #chatAllowsTool} for a skill. */
    public boolean chatAllowsSkill(String chatId, String skill) {
        ChatToolSet s = chatToolSet(chatId);
        return s == null || s.allowsSkill(skill);
    }

    /** The tool_use ids of the chat whose results carried untrusted output; empty when none or the chat is unknown. */
    public Set<String> taintedToolUses(String chatId) {
        String raw = store.find(chatId).map(ChatSessionData::taintedToolUses).orElse(null);
        Set<String> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return out;
        for (String id : raw.split(",")) if (!id.isBlank()) out.add(id.strip());
        return out;
    }

    /** Stores the tainted tool_use ids of the chat; a no-op for an unknown (deleted) chat or an unchanged set. */
    public synchronized void setTaintedToolUses(String chatId, Collection<String> ids) {
        String v = ids == null || ids.isEmpty() ? null : String.join(",", new TreeSet<>(ids));
        for (int attempt = 0; ; attempt++) {
            Optional<ChatSessionData> current = store.find(chatId);
            if (current.isEmpty() || Objects.equals(v, current.get().taintedToolUses())) return;
            try {
                store.save(current.get().withTaintedToolUses(v));
                return;
            } catch (ChatSaveConflictException e) {
                if (attempt >= SAVE_RETRIES) throw e;
            }
        }
    }

    /** How many times a save that met a conflicting writer reads the chat again and retries. */
    private static final int SAVE_RETRIES = 3;

    /**
     * Applies {@code change} to the stored chat and saves it; a conflicting save of another writer (a field of the
     * row, on another node) is read again and the change applied on top of it.
     */
    private void update(String chatId, java.util.function.UnaryOperator<ChatSessionData> change) {
        for (int attempt = 0; ; attempt++) {
            try {
                store.save(change.apply(get(chatId)));
                return;
            } catch (ChatSaveConflictException e) {
                if (attempt >= SAVE_RETRIES) throw e;
            }
        }
    }

    public synchronized void setTitle(String chatId, String title) {
        update(chatId, c -> c.withTitle(title));
    }
}
