package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.llm.testing.FakeLlmServer;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class LiteLlmModelClientTest {
    private static final ObjectMapper M = new ObjectMapper();
    private static final String OK = "{\"choices\":[{\"message\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}";
    private static final String BUDGET = "{\"error\":{\"message\":\"Budget has been exceeded! Current cost: 5.1, "
            + "Max budget: 5.0\",\"type\":\"budget_exceeded\",\"param\":null,\"code\":\"429\"}}";

    private FakeLlmServer server;

    @AfterEach
    void stop() {
        LiteLlmModelClient.budgetResetLookup(null);
        if (server != null) server.close();
    }

    private LiteLlmModelClient client(int maxRetries) {
        LlmSettings s = new LlmSettings("litellm", server.url() + "/v1", "sk-virtual", "alias", 100, maxRetries, 30, 300,
                true, false, false, 0, false);
        return new LiteLlmModelClient(s, M, 1);
    }

    private static ModelRequest request(String chatId) {
        return new ModelRequest(chatId, "sys", null, M.createArrayNode().add(M.createObjectNode()
                .put("role", "user").put("content", "hello")), List.of(), 50);
    }

    @Test
    void providerIsRegisteredAndBuiltIn() {
        assertInstanceOf(LiteLlmModelClient.class,
                ModelClients.from(new LlmSettings("litellm", "http://x/v1", "k", "m", 10, 0, 5, 300, true, false, false, 0, false), M));
        assertInstanceOf(LiteLlmModelClient.class, ModelClientFactory.create("litellm", "k", null, null, 100, M));
        ProviderSettings p = new ProviderCatalog(List.of(), M, 100,
                org.kendar.llm.harness.auth.OAuthCredentialResolver.none()).find("litellm");
        assertNotNull(p);
        assertEquals("litellm", p.effectiveType());
    }

    @Test
    void sendsUserAndMetadata() throws Exception {
        server = new FakeLlmServer("/").okBody(OK);
        CallerScope.call(HarnessPrincipal.of("u7"), () -> client(0).complete(request("chat-1")));
        JsonNode body = M.readTree(server.requestBodies().get(0));
        assertEquals("u7", body.path("user").asText());
        assertEquals("chat-1", body.path("metadata").path("jllm_chat_id").asText());
        assertEquals("shared", body.path("metadata").path("jllm_credential").asText());
        assertEquals("Bearer sk-virtual", server.authorizationHeaders().get(0));
    }

    @Test
    void noCallerNoUserField() throws Exception {
        server = new FakeLlmServer("/").okBody(OK);
        client(0).complete(request(null));
        JsonNode body = M.readTree(server.requestBodies().get(0));
        assertFalse(body.has("user"));
        assertFalse(body.path("metadata").has("jllm_chat_id"));
    }

    @Test
    void credentialKindUserWhenTheCallCarriesTheCallersOwnKey() throws Exception {
        server = new FakeLlmServer("/").okBody(OK);
        LiteLlmModelClient c = client(0);
        c.authSource(caller -> new org.kendar.llm.harness.auth.AuthProvider() {
            @Override
            public java.util.Map<String, String> headers() {
                OwnKeyCall.credential("user");
                return java.util.Map.of("authorization", "Bearer sk-own");
            }

            @Override
            public void onUnauthorized() {
            }
        });
        CallerScope.call(HarnessPrincipal.of("u7"), () -> new PricingModelClient(c, null).complete(request("c")));
        JsonNode body = M.readTree(server.requestBodies().get(0));
        assertEquals("user", body.path("metadata").path("jllm_credential").asText());
    }

    @Test
    void costHeaderOverridesTheEstimate() {
        server = new FakeLlmServer("/").okBody(OK).responseHeader("x-litellm-response-cost", "0.0421");
        ModelPricing price = new ModelPricing(1.0, 1.0, null, null, null); // would estimate 15 USD
        ModelResponse r = new PricingModelClient(client(0), price).complete(request("c"));
        assertEquals(0.0421, r.usage().costUsd(), 1e-12);
        assertEquals(0, r.usage().unpricedTurns());
    }

    @Test
    void withoutTheHeaderTheEstimateStays() {
        server = new FakeLlmServer("/").okBody(OK);
        ModelPricing price = new ModelPricing(1.0, 1.0, null, null, null);
        ModelResponse r = new PricingModelClient(client(0), price).complete(request("c"));
        assertEquals(15.0, r.usage().costUsd(), 1e-9);
    }

    @Test
    void budgetExceededIsNotRetriedAndNamesTheReset() {
        server = new FakeLlmServer("/").statuses(429, 200).okBody(OK).errorBody(BUDGET);
        LiteLlmModelClient.budgetResetLookup(u -> "u1".equals(u) ? Instant.parse("2027-01-01T00:00:00Z") : null);
        var e = assertThrows(ModelException.BudgetExceeded.class,
                () -> CallerScope.call(HarnessPrincipal.of("u1"), () -> client(5).complete(request("c"))));
        assertEquals("budget used up, resets 2027-01-01", e.getMessage());
        assertEquals(1, server.calls());
    }

    @Test
    void budgetExceededWithoutLookupHasNoDate() {
        server = new FakeLlmServer("/").statuses(400).errorBody(
                "{\"error\":{\"message\":\"ExceededBudget: User=u over budget\",\"type\":\"None\",\"code\":\"400\"}}");
        var e = assertThrows(ModelException.BudgetExceeded.class, () -> client(5).complete(request("c")));
        assertEquals("budget used up", e.getMessage());
        assertEquals(1, server.calls());
    }

    @Test
    void budgetExceededIsNotRetriedWhenStreaming() {
        server = new FakeLlmServer("/").statuses(429).errorBody(BUDGET);
        assertThrows(ModelException.BudgetExceeded.class, () -> client(5).stream(request("c"), CancelToken.NONE,
                new StreamListener() {
                }));
        assertEquals(1, server.calls());
    }

    @Test
    void budgetErrorInsideA200BodyIsABudgetErrorNotRetried() {
        server = new FakeLlmServer("/").statuses(200).okBody(BUDGET);
        LiteLlmModelClient.budgetResetLookup(u -> "u1".equals(u) ? Instant.parse("2027-01-01T00:00:00Z") : null);
        var e = assertThrows(ModelException.BudgetExceeded.class,
                () -> CallerScope.call(HarnessPrincipal.of("u1"), () -> client(5).complete(request("c"))));
        assertEquals("budget used up, resets 2027-01-01", e.getMessage());
        assertEquals(1, server.calls());
    }

    @Test
    void otherErrorsInsideA200BodyStayPlainFailures() {
        server = new FakeLlmServer("/").statuses(200).okBody("{\"error\":{\"message\":\"model overloaded\"}}");
        var e = assertThrows(ModelException.class, () -> client(5).complete(request("c")));
        assertFalse(e instanceof ModelException.BudgetExceeded);
    }

    @Test
    void budgetErrorChunkInTheStreamIsABudgetErrorNotRetried() {
        server = new FakeLlmServer("/").statuses(200).contentType("text/event-stream")
                .okBody("data: " + BUDGET + "\n\n");
        var e = assertThrows(ModelException.BudgetExceeded.class, () -> client(5).stream(request("c"), CancelToken.NONE,
                new StreamListener() {
                }));
        assertEquals("budget used up", e.getMessage());
        assertEquals(1, server.calls());
    }

    @Test
    void budgetErrorInA200IsNotPassedToTheNextProvider() {
        server = new FakeLlmServer("/").statuses(200).okBody(BUDGET);
        ModelClient next = mock(ModelClient.class);
        LiteLlmModelClient lite = client(5);
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("lite", () -> lite, c -> true),
                new FallbackModelClient.Candidate("next", () -> next, c -> true)));
        assertThrows(ModelException.BudgetExceeded.class, () -> f.complete(request("c")));
        verifyNoInteractions(next);
    }

    @Test
    void budgetErrorIsNotPassedToTheNextProvider() {
        server = new FakeLlmServer("/").statuses(429).errorBody(BUDGET);
        ModelClient next = mock(ModelClient.class);
        LiteLlmModelClient lite = client(5);
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("lite", () -> lite, c -> true),
                new FallbackModelClient.Candidate("next", () -> next, c -> true)));
        assertThrows(ModelException.BudgetExceeded.class, () -> f.complete(request("c")));
        verifyNoInteractions(next);
    }

    @Test
    void rateLimit429IsRetriedHonouringRetryAfter() {
        server = new FakeLlmServer("/").statuses(429, 429, 200).okBody(OK).responseHeader("retry-after", "0")
                .errorBody("{\"error\":{\"message\":\"Max parallel request limit reached\",\"type\":\"None\","
                        + "\"code\":\"429\"}}");
        ModelResponse r = client(3).complete(request("c"));
        assertEquals("hi", r.content().get(0).path("text").asText());
        assertEquals(3, server.calls());
    }

    @Test
    void virtualKeyNeverInErrorMessages() {
        server = new FakeLlmServer("/").statuses(500).errorBody("{\"error\":\"internal\"}");
        var e = assertThrows(ModelException.class, () -> client(0).complete(request("c")));
        assertFalse(e.getMessage().contains("sk-virtual"));
    }
}
