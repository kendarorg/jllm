package org.kendar.llm.harness.session;

import org.kendar.llm.harness.error.HarnessFailure;

/**
 * A save of a chat was refused: the stored chat is no longer the one the writer read. Thrown by
 * {@link ChatSessionStore#save} when the stored version moved on, and by the chat service when another writer changed
 * the message log under a run (a stale run on a node cut off from the cluster while another node took it over).
 */
public class ChatSaveConflictException extends IllegalStateException implements HarnessFailure {

    private final String chatId;

    public ChatSaveConflictException(String chatId, String message) {
        super(message);
        this.chatId = chatId;
    }

    public String chatId() {
        return chatId;
    }
}
