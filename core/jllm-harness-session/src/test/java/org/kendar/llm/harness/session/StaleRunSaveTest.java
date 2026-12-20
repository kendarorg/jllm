package org.kendar.llm.harness.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two services on one store stand for two nodes: the run of the node cut off from the cluster (stale) must not
 * overwrite the log the node that took the run over saved.
 */
class StaleRunSaveTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ArrayNode with(ArrayNode messages, String role, String text) {
        messages.addObject().put("role", role).put("content", text);
        return messages;
    }

    private static void staleRunIsRefused(ChatSessionStore store) {
        ChatSessionService stale = new ChatSessionService(store, "a", MAPPER);
        ChatSessionService taker = new ChatSessionService(store, "a", MAPPER);
        String id = stale.create("t").chatId();

        ArrayNode run = stale.runMessages(stale.get(id));
        stale.saveMessages(id, with(run, "user", "hello"));

        // another node takes the run over: it reads the log and goes on
        ArrayNode taken = taker.runMessages(taker.get(id));
        taker.saveMessages(id, with(taken, "assistant", "from the other node"));
        taker.endRun(id);

        ChatSaveConflictException e = assertThrows(ChatSaveConflictException.class,
                () -> stale.saveMessages(id, with(run, "assistant", "stale")));
        assertEquals(id, e.chatId());
        assertEquals(2, stale.messages(stale.get(id)).size(), "the other node's log is kept");
        assertEquals("from the other node", stale.messages(stale.get(id)).get(1).path("content").asText());
        stale.endRun(id);

        // once the stale run ended, this node writes the chat again
        ArrayNode next = stale.runMessages(stale.get(id));
        stale.saveMessages(id, with(next, "user", "again"));
        assertEquals(3, stale.messages(stale.get(id)).size());
        stale.endRun(id);
    }

    private static void fieldChangesOfAnotherNodeDoNotStopARun(ChatSessionStore store) {
        ChatSessionService runner = new ChatSessionService(store, "a", MAPPER);
        ChatSessionService other = new ChatSessionService(store, "a", MAPPER);
        String id = runner.create("t").chatId();
        ArrayNode run = runner.runMessages(runner.get(id));
        runner.saveMessages(id, with(run, "user", "hello"));
        other.setTitle(id, "renamed elsewhere");
        runner.saveMessages(id, with(run, "assistant", "answer"));
        runner.endRun(id);
        ChatSessionData c = runner.get(id);
        assertEquals("renamed elsewhere", c.title());
        assertEquals(2, c.messageCount());
    }

    private static void savesOutsideARunAreNotChecked(ChatSessionStore store) {
        ChatSessionService a = new ChatSessionService(store, "a", MAPPER);
        ChatSessionService b = new ChatSessionService(store, "a", MAPPER);
        String id = a.create("t").chatId();
        ArrayNode run = a.runMessages(a.get(id));
        a.saveMessages(id, with(run, "user", "one"));
        a.endRun(id);
        b.saveMessages(id, with(b.messages(b.get(id)), "assistant", "two"));
        a.saveMessages(id, MAPPER.createArrayNode()); // e.g. a clear on the first node
        assertEquals(0, a.get(id).messageCount());
    }

    private static void allCases(Function<String, ChatSessionStore> stores) {
        staleRunIsRefused(stores.apply("1"));
        fieldChangesOfAnotherNodeDoNotStopARun(stores.apply("2"));
        savesOutsideARunAreNotChecked(stores.apply("3"));
    }

    @Test
    void inMemoryStore() {
        allCases(n -> new InMemoryChatSessionStore());
    }

    @Test
    void fileStore(@org.junit.jupiter.api.io.TempDir Path root) {
        allCases(n -> new FileChatSessionStore(root.resolve(n), MAPPER));
    }

    @Test
    void restoreReplacesWhateverVersionIsStored() {
        ChatSessionService s = new ChatSessionService(new InMemoryChatSessionStore(), "a", MAPPER);
        ChatSessionData c = s.create("t");
        s.setTitle(c.chatId(), "x");
        ChatSessionData restored = s.restore(c.withMessagesJson("{\"role\":\"user\",\"content\":\"b\"}"));
        assertEquals("t", restored.title());
        assertEquals(List.of("b"), List.of(s.messages(s.get(c.chatId())).get(0).path("content").asText()));
    }
}
