package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.auth.AuthProvider;
import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;

import java.net.http.HttpHeaders;
import java.time.Instant;
import java.util.function.Function;

/**
 * Client of a LiteLLM proxy: the OpenAI-compatible client plus what the proxy uses for attribution and limits.
 * <ul>
 *   <li>every request carries {@code user} (the caller's id, when there is one) and {@code metadata}
 *       ({@code jllm_chat_id}, {@code jllm_credential}: {@code user} or {@code shared});</li>
 *   <li>{@code x-litellm-response-cost} of a response is the cost of that call (it replaces the local estimate);</li>
 *   <li>a budget-exceeded error is {@link ModelException.BudgetExceeded}: not retried, not passed to another
 *       provider; RPM/TPM 429 keep the normal retry with {@code retry-after}.</li>
 * </ul>
 */
public class LiteLlmModelClient extends OpenAiCompatModelClient {

    /** Request field naming the end user (spend attribution). */
    static final String USER_FIELD = "user";
    static final String METADATA_FIELD = "metadata";
    static final String CHAT_KEY = "jllm_chat_id";
    static final String CREDENTIAL_KEY = "jllm_credential";
    static final String COST_HEADER = "x-litellm-response-cost";

    private static volatile Function<String, Instant> resetLookup = user -> null;

    /**
     * When the budget of a user resets, for the message of a budget error: user id to instant, null when unknown.
     * Process-wide, set once by the host (typically from {@link LiteLlmAdminClient#userInfo}, cached); must not
     * block for long. Without it the message just says the budget is used up.
     */
    public static void budgetResetLookup(Function<String, Instant> lookup) {
        resetLookup = lookup == null ? user -> null : lookup;
    }

    public LiteLlmModelClient(LlmSettings cfg, ObjectMapper mapper) {
        super(cfg, mapper);
    }

    /** As the base, with the backoff of the first retry set (tests). */
    public LiteLlmModelClient(LlmSettings cfg, ObjectMapper mapper, long backoffBaseMs) {
        super(cfg, mapper, backoffBaseMs);
    }

    @Override
    protected void decorate(ObjectNode body, ModelRequest req, AuthProvider auth) {
        HarnessPrincipal caller = CallerScope.current();
        if (caller != null && caller.id() != null && !caller.id().isBlank()) body.put(USER_FIELD, caller.id());
        ObjectNode meta = body.putObject(METADATA_FIELD);
        if (req.chatId() != null && !req.chatId().isBlank()) meta.put(CHAT_KEY, req.chatId());
        meta.put(CREDENTIAL_KEY, credentialKind(auth));
        if (cfg().cacheControl()) addCacheControl(body);
    }

    /**
     * Marks the system message and the trailing message with an Anthropic {@code cache_control} breakpoint, in the
     * message-level shape LiteLLM recognizes for string content ({@code {"cache_control": {"type": "ephemeral"}}}
     * next to {@code role}/{@code content}). Only meaningful when the LiteLLM model behind this provider is an
     * Anthropic/Bedrock Claude model: LiteLLM translates it for those, and otherwise it is either ignored (OpenAI,
     * whose caching is automatic) or passed through unrecognized, which is why {@link LlmSettings#cacheControl()}
     * must be opted into per provider rather than always on.
     */
    static void addCacheControl(ObjectNode body) {
        JsonNode messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty()) return;
        ArrayNode msgs = (ArrayNode) messages;
        for (JsonNode m : msgs) {
            if ("system".equals(m.path("role").asText())) ((ObjectNode) m).putObject("cache_control").put("type", "ephemeral");
        }
        JsonNode last = msgs.get(msgs.size() - 1);
        if (!last.has("cache_control")) ((ObjectNode) last).putObject("cache_control").put("type", "ephemeral");
    }

    /**
     * {@code user} when the call carries the caller's own credential, else {@code shared}. The credential lookup of
     * the call is made once here so the kind is known before the body is sent (the headers are looked up again by the
     * transport; the authentication reports the kind once per call).
     */
    private static String credentialKind(AuthProvider auth) {
        if (auth == null) return "shared";
        auth.headers(); // LoginRequiredException: the user has to connect, nothing is sent
        return OwnKeyCall.own() ? "user" : "shared";
    }

    @Override
    protected ResponseHooks hooks() {
        return HOOKS;
    }

    /** The budget error when the body says so (the same reading for an error status and an error inside a 200), else null. */
    private static ModelException budgetError(String body) {
        if (!LiteLlmErrors.isBudgetExceeded(body)) return null;
        HarnessPrincipal caller = CallerScope.current();
        Instant resets = null;
        if (caller != null && caller.id() != null) {
            try {
                resets = resetLookup.apply(caller.id());
            } catch (RuntimeException e) { // boundary: a failing lookup only loses the date
                resets = null;
            }
        }
        return new ModelException.BudgetExceeded(resets);
    }

    private static final ResponseHooks HOOKS = new ResponseHooks() {
        @Override
        public ModelException classify(int status, String body, HttpHeaders headers) {
            return budgetError(body);
        }

        @Override
        public ModelException classifyOk(String json) {
            return budgetError(json);
        }

        @Override
        public void onSuccess(HttpHeaders headers) {
            headers.firstValue(COST_HEADER).ifPresent(v -> {
                try {
                    ReportedCost.report(Double.parseDouble(v.trim()));
                } catch (NumberFormatException ignored) {
                    // no usable cost: the local estimate stays
                }
            });
        }
    };
}
