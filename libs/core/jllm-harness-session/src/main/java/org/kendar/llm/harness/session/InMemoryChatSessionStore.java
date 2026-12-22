package org.kendar.llm.harness.session;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class InMemoryChatSessionStore implements ChatSessionStore {

    private final Map<String, ChatSessionData> store = new ConcurrentHashMap<>();

    /** Conditional on the version, as {@link ChatSessionStore#save} says. */
    @Override
    public ChatSessionData save(ChatSessionData session) {
        ChatSessionData saved = session.withVersion(session.version() + 1);
        store.compute(session.chatId(), (id, stored) -> {
            long at = stored == null ? 0 : stored.version();
            if (at != session.version()) {
                throw new ChatSaveConflictException(id, "Chat " + id + " not saved: stored at version " + at
                        + ", written from version " + session.version());
            }
            return saved;
        });
        return saved;
    }

    @Override
    public Optional<ChatSessionData> find(String chatId) {
        return Optional.ofNullable(store.get(chatId));
    }

    @Override
    public List<ChatSessionData> list(ChatVisibility visibility) {
        List<ChatSessionData> out = new ArrayList<>(store.values().stream().filter(visibility::matches).toList());
        out.sort(Comparator.comparing(ChatSessionData::updatedAt).reversed());
        return out;
    }

    @Override
    public void delete(String chatId) {
        store.remove(chatId);
    }
}
