package org.kendar.llm.harness.session;

import java.util.List;
import java.util.Optional;

/** Persistence port for chats. Rows are scoped strictly by chatId. */
public interface ChatSessionStore {

    /**
     * Conditional save on {@link ChatSessionData#version()}: version 0 inserts a chat whose id is not stored yet, any
     * other version replaces the stored chat only while the stored version is still that one. Returns the chat with
     * its new version (the stored one plus 1; 1 for an insert).
     *
     * @throws ChatSaveConflictException when the chat exists (insert) or its stored version is another one (a
     *                                   writer that read an older copy, nothing is written)
     */
    ChatSessionData save(ChatSessionData session);

    Optional<ChatSessionData> find(String chatId);

    /** The chats {@code visibility} admits, most recently updated first; the filter runs in the store. */
    List<ChatSessionData> list(ChatVisibility visibility);

    void delete(String chatId);
}
