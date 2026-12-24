package org.kendar.llm.harness.llm.testing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.llm.Usage;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** A {@link ModelClient} with no HTTP: answers each request from a script, recording the requests. */
public final class ScriptedModelClient implements ModelClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final List<Function<ModelRequest, ModelResponse>> script = new ArrayList<>();
    private final List<ModelRequest> requests = new CopyOnWriteArrayList<>();
    private int next;

    /** A response with a single text block. */
    public static ModelResponse text(String text) {
        ArrayNode content = MAPPER.createArrayNode();
        content.addObject().put("type", "text").put("text", text);
        return new ModelResponse(content, "end_turn", new Usage(1, 1, 0, 0, 0, 0, 0, 0));
    }

    public ScriptedModelClient then(ModelResponse response) {
        script.add(r -> response);
        return this;
    }

    public ScriptedModelClient then(Function<ModelRequest, ModelResponse> response) {
        script.add(response);
        return this;
    }

    /** The response the script gives next; the last one repeats. */
    private synchronized Function<ModelRequest, ModelResponse> take() {
        if (script.isEmpty()) throw new IllegalStateException("empty script");
        return script.get(Math.min(next++, script.size() - 1));
    }

    public List<ModelRequest> requests() {
        return List.copyOf(requests);
    }

    @Override
    public ModelResponse complete(ModelRequest request) {
        requests.add(request);
        return take().apply(request);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
        ArrayNode messages = MAPPER.createArrayNode();
        messages.addObject().put("role", "user").put("content", user);
        ModelResponse r = complete(new ModelRequest(null, system, null, messages, List.of(), maxTokens));
        StringBuilder sb = new StringBuilder();
        r.content().forEach(b -> {
            if ("text".equals(b.path("type").asText())) sb.append(b.path("text").asText());
        });
        return sb.toString();
    }
}
