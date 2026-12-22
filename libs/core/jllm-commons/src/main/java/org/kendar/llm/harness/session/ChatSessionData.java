package org.kendar.llm.harness.session;

import org.kendar.llm.harness.llm.Usage;

import java.time.Instant;

/**
 * Persisted state of one chat.
 *
 * @param messagesJson JSON lines, one message per line; empty in rows returned by {@link ChatSessionStore#list()}
 *                     of a store that loads the log lazily
 * @param toolGroups   comma-separated tool groups enabled for the chat; "*" = all; null = not chosen yet
 * @param reasoningTokens the part of {@code outputTokens} spent on thinking, never added to a total
 * @param estimatedReasoningTokens the part of {@code reasoningTokens} estimated from the reasoning text
 * @param messageCount number of messages in the log (kept in the row, so listing chats does not read the log)
 * @param principal    id of the user the embedder attached to the chat at creation; null = no principal (single-user).
 *                     Only the id is stored: roles and attributes are resolved again on each use.
 * @param chatTools    JSON of the per-chat tool set (tools, MCP servers, REST APIs, skills offered when the chat
 *                     started, and the ones switched off for this chat only); null = none, the global set applies
 * @param taintedToolUses comma-separated tool_use ids whose results carried untrusted output (taint gating survives a
 *                     restart); null or empty = none
 * @param version      the stored version this copy was read at, raised by every save; 0 = never stored. A save
 *                     names it and is refused when the stored chat moved on ({@link ChatSessionStore#save})
 */
public record ChatSessionData(String chatId, String agentId, String title, String mode, String messagesJson,
                              String toolGroups, long inputTokens, long outputTokens, long cacheReadTokens,
                              long cacheCreationTokens, long reasoningTokens, long estimatedReasoningTokens,
                              Instant createdAt, Instant updatedAt, int messageCount,
                              long qualifierInputTokens, long qualifierOutputTokens, String principal,
                              String chatTools, String taintedToolUses, double costUsd, int unpricedTurns,
                              long version) {

    public static ChatSessionData create(String chatId, String agentId, String title) {
        return create(chatId, agentId, title, null);
    }

    public static ChatSessionData create(String chatId, String agentId, String title, String principal) {
        Instant now = Instant.now();
        return new ChatSessionData(chatId, agentId, title, "DEFAULT", "", null, 0, 0, 0, 0, 0, 0, now, now, 0, 0, 0, principal,
                null, null, 0, 0, 0);
    }

    public ChatSessionData withTaintedToolUses(String v) {
        return new ChatSessionData(chatId, agentId, title, mode, messagesJson, toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt, messageCount, qualifierInputTokens,
                qualifierOutputTokens, principal, chatTools, v, costUsd, unpricedTurns, version);
    }

    public ChatSessionData withTitle(String v) {
        return new ChatSessionData(chatId, agentId, v, mode, messagesJson, toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt, messageCount, qualifierInputTokens, qualifierOutputTokens, principal, chatTools, taintedToolUses, costUsd, unpricedTurns, version);
    }

    public ChatSessionData withMode(String v) {
        return new ChatSessionData(chatId, agentId, title, v, messagesJson, toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt, messageCount, qualifierInputTokens, qualifierOutputTokens, principal, chatTools, taintedToolUses, costUsd, unpricedTurns, version);
    }

    public ChatSessionData withMessagesJson(String v) {
        return new ChatSessionData(chatId, agentId, title, mode, v, toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, Instant.now(), countLines(v), qualifierInputTokens,
                qualifierOutputTokens, principal, chatTools, taintedToolUses, costUsd, unpricedTurns, version);
    }

    public ChatSessionData withToolGroups(String v) {
        return new ChatSessionData(chatId, agentId, title, mode, messagesJson, v, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt, messageCount, qualifierInputTokens, qualifierOutputTokens, principal, chatTools, taintedToolUses, costUsd, unpricedTurns, version);
    }

    public ChatSessionData withUsageAdded(Usage u) {
        return new ChatSessionData(chatId, agentId, title, mode, messagesJson, toolGroups, inputTokens + u.inputTokens(),
                outputTokens + u.outputTokens(), cacheReadTokens + u.cacheReadTokens(),
                cacheCreationTokens + u.cacheCreationTokens(), reasoningTokens + u.reasoningTokens(),
                estimatedReasoningTokens + u.estimatedReasoningTokens(), createdAt, updatedAt, messageCount,
                qualifierInputTokens, qualifierOutputTokens, principal, chatTools, taintedToolUses,
                costUsd + u.costUsd(), unpricedTurns + u.unpricedTurns(), version);
    }

    /** The chat's totals as a {@link Usage}. */
    public Usage usage() {
        return new Usage(inputTokens, outputTokens, cacheReadTokens, cacheCreationTokens, reasoningTokens,
                estimatedReasoningTokens, costUsd, unpricedTurns);
    }

    /** Tokens spent by the noise-command qualifier; kept apart from the chat's own usage. */
    public ChatSessionData withQualifierUsageAdded(long in, long out) {
        return new ChatSessionData(chatId, agentId, title, mode, messagesJson, toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt, messageCount, qualifierInputTokens + in,
                qualifierOutputTokens + out, principal, chatTools, taintedToolUses, costUsd, unpricedTurns, version);
    }

    public ChatSessionData withChatTools(String v) {
        return new ChatSessionData(chatId, agentId, title, mode, messagesJson, toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt, messageCount, qualifierInputTokens,
                qualifierOutputTokens, principal, v, taintedToolUses, costUsd, unpricedTurns, version);
    }

    /** Same chat with another {@link #version()} (what a store returns after a save). */
    public ChatSessionData withVersion(long v) {
        return new ChatSessionData(chatId, agentId, title, mode, messagesJson, toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt,
                messageCount, qualifierInputTokens, qualifierOutputTokens, principal, chatTools, taintedToolUses,
                costUsd, unpricedTurns, v);
    }

    /** Same row without the log (for listing). */
    public ChatSessionData withoutMessages() {
        return new ChatSessionData(chatId, agentId, title, mode, "", toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt, messageCount, qualifierInputTokens, qualifierOutputTokens, principal, chatTools, taintedToolUses, costUsd, unpricedTurns, version);
    }

    /** Same row with the log attached (as loaded from disk); the update time is kept. */
    public ChatSessionData withLoadedMessages(String v) {
        return new ChatSessionData(chatId, agentId, title, mode, v, toolGroups, inputTokens, outputTokens,
                cacheReadTokens, cacheCreationTokens, reasoningTokens, estimatedReasoningTokens, createdAt, updatedAt, countLines(v), qualifierInputTokens, qualifierOutputTokens, principal, chatTools, taintedToolUses, costUsd, unpricedTurns, version);
    }

    /** True for a reference line ({@code {"ignore":true,...}}): kept in the log file, never part of the context. */
    static boolean isReference(String line) {
        return line.startsWith("{\"ignore\":true");
    }

    static int countLines(String v) {
        if (v == null || v.isBlank()) return 0;
        int n = 0;
        for (String l : v.split("\n")) if (!l.isBlank() && !isReference(l)) n++;
        return n;
    }
}
