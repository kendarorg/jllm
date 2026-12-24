package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline, deterministic model client: echoes the input, lists and calls the tools of the request, replays canned
 * responses. The state (canned queue, pending flows, latency) is kept per chat, named by {@link ModelRequest#chatId()}: the main agent and its sub-agents share it, other chats do not; requests of no chat (null id) share one separate bucket. Nothing but the settings default latency lives
 * on the client itself. A fresh instance
 * that is first called with an existing conversation rebuilds the state by replaying its user turns, so a resumed
 * session continues where it was.
 */
public final class FakeModelClient implements ModelClient {
    private static final Pattern CHUNK = Pattern.compile("(?s)\\s*\\S+|\\s+");

    private final long latencyMs;
    private final ObjectMapper mapper;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /** The state of one chat: the main agent and its sub-agents share it. */
    private static final class Session {
        final FakeScript script;
        boolean seeded;

        Session(FakeScript script) {
            this.script = script;
        }
    }

    public FakeModelClient(long latencyMs, ObjectMapper mapper) {
        this.latencyMs = Math.max(0, latencyMs);
        this.mapper = mapper;
    }

    @Override
    public ModelResponse complete(ModelRequest request) {
        return complete(request, CancelToken.NONE);
    }

    @Override
    public ModelResponse complete(ModelRequest request, CancelToken cancel) {
        return answer(request, cancel, StreamListener.NONE, false);
    }

    @Override
    public ModelResponse stream(ModelRequest request, CancelToken cancel, StreamListener listener) {
        return answer(request, cancel, listener == null ? StreamListener.NONE : listener, true);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
        ArrayNode messages = mapper.createArrayNode();
        messages.addObject().put("role", "user").put("content", user);
        ModelResponse r = complete(new ModelRequest(chatId, system, null, messages, List.of(), maxTokens));
        StringBuilder sb = new StringBuilder();
        r.content().forEach(b -> {
            if ("text".equals(b.path("type").asText())) sb.append(b.path("text").asText());
        });
        return sb.toString();
    }

    private ModelResponse answer(ModelRequest request, CancelToken cancel, StreamListener listener, boolean stream) {
        CancelToken token = cancel == null ? CancelToken.NONE : cancel;
        checkCancelled(token);
        Session session = sessions.computeIfAbsent(request.chatId() == null ? "" : request.chatId(), k -> new Session(new FakeScript(mapper, latencyMs)));
        FakeReply reply = reply(session, request);
        long latency = session.script.latencyMs();
        pause(token, latency);
        if (reply.errorStatus() != 0) {
            throw new ModelException("Fake API error " + reply.errorStatus() + ": " + reply.errorMessage());
        }
        ArrayNode content = mapper.createArrayNode();
        int block = 0;
        if (!reply.text().isEmpty() || reply.toolUses().isEmpty()) {
            content.addObject().put("type", "text").put("text", reply.text());
            if (stream) streamText(block, reply.text(), listener, token, latency);
            block++;
        }
        for (FakeReply.ToolUse u : reply.toolUses()) {
            String id = "toolu_fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            ObjectNode b = content.addObject();
            b.put("type", "tool_use").put("id", id).put("name", u.name());
            b.set("input", u.input());
            if (stream) listener.onToolCall(block, id, u.name(), u.input().toString());
            block++;
        }
        return new ModelResponse(content, reply.stopReason(), usage(request, reply));
    }

    private FakeReply reply(Session session, ModelRequest request) {
        List<FakeScript.Input> inputs = FakeScript.inputsOf(request.messages());
        synchronized (session) {
            if (!session.seeded) {
                session.seeded = true;
                for (int i = 0; i < inputs.size() - 1; i++) session.script.step(inputs.get(i), request.tools());
            }
            FakeScript.Input last = inputs.isEmpty() ? FakeScript.Input.text("") : inputs.get(inputs.size() - 1);
            return session.script.step(last, request.tools());
        }
    }

    private static void streamText(int block, String text, StreamListener listener, CancelToken cancel, long latency) {
        Matcher m = CHUNK.matcher(text);
        boolean first = true;
        while (m.find()) {
            if (!first) pause(cancel, latency);
            first = false;
            listener.onText(block, m.group());
        }
    }

    private static void pause(CancelToken cancel, long latency) {
        checkCancelled(cancel);
        if (latency <= 0) return;
        try {
            cancel.sleep(latency);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelCancelledException();
        }
    }

    private static void checkCancelled(CancelToken cancel) {
        if (cancel.isCancelled()) throw new ModelCancelledException();
    }

    /** Estimated as characters / 4. */
    private static Usage usage(ModelRequest request, FakeReply reply) {
        int in = (request.pinnedSystem() == null ? 0 : request.pinnedSystem().length())
                + (request.extraSystem() == null ? 0 : request.extraSystem().length())
                + (request.messages() == null ? 0 : request.messages().toString().length());
        int out = reply.text().length();
        for (FakeReply.ToolUse u : reply.toolUses()) out += u.name().length() + u.input().toString().length();
        return new Usage(in / 4, out / 4, 0, 0, 0, 0, 0, 0);
    }
}
