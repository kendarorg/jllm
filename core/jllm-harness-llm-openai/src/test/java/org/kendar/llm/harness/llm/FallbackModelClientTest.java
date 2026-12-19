package org.kendar.llm.harness.llm;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.auth.LoginRequiredException;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FallbackModelClientTest {

    private static ModelClient failing(String msg) {
        ModelClient c = mock(ModelClient.class);
        when(c.simpleComplete(any(), any(), any(), anyInt())).thenThrow(new ModelException(msg));
        return c;
    }

    private static ModelClient ok(String text) {
        ModelClient c = mock(ModelClient.class);
        when(c.simpleComplete(any(), any(), any(), anyInt())).thenReturn(text);
        return c;
    }

    @Test
    void movesToTheNextProviderOnFailure() {
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> failing("HTTP 503"), c -> true),
                new FallbackModelClient.Candidate("b", () -> ok("from-b"), c -> true)));
        List<String> switched = new ArrayList<>();
        assertEquals("from-b", FallbackNotice.call(switched::add, () -> f.simpleComplete(null, "s", "u", 10)));
        assertEquals(List.of("b"), switched);
    }

    @Test
    void contextOverflowIsNotRetriedElsewhere() {
        ModelClient b = ok("x");
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> failing("prompt is too long"), c -> true),
                new FallbackModelClient.Candidate("b", () -> b, c -> true)));
        assertThrows(ModelException.class, () -> f.simpleComplete(null, "s", "u", 10));
        verifyNoInteractions(b);
    }

    @Test
    void budgetExceededIsNotRetriedElsewhere() {
        ModelClient b = ok("x");
        ModelClient a = mock(ModelClient.class);
        when(a.simpleComplete(any(), any(), any(), anyInt())).thenThrow(new ModelException.BudgetExceeded(null));
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> a, c -> true),
                new FallbackModelClient.Candidate("b", () -> b, c -> true)));
        assertThrows(ModelException.BudgetExceeded.class, () -> f.simpleComplete(null, "s", "u", 10));
        verifyNoInteractions(b);
    }

    @Test
    void failsWithTheLastErrorWhenAllFail() {
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> failing("a down"), c -> true),
                new FallbackModelClient.Candidate("b", () -> failing("b down"), c -> true)));
        ModelException e = assertThrows(ModelException.class, () -> f.simpleComplete(null, "s", "u", 10));
        assertEquals("b down", e.getMessage());
    }

    @Test
    void aProviderThatCannotAuthenticateIsSkippedAndNeverBuilt() {
        boolean[] built = {false};
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> {
                    built[0] = true;
                    return ok("from-a");
                }, c -> false),
                new FallbackModelClient.Candidate("b", () -> ok("from-b"), c -> true)));
        List<String> switched = new ArrayList<>();
        assertEquals("from-b", FallbackNotice.call(switched::add, () -> f.simpleComplete(null, "s", "u", 10)));
        assertFalse(built[0]);
        assertEquals(List.of("b"), switched);
    }

    @Test
    void whenNoneCanAuthenticateTheFirstConnectPromptIsSurfaced() {
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> ok("x"), c -> false),
                new FallbackModelClient.Candidate("b", () -> ok("y"), c -> false)));
        LoginRequiredException e = assertThrows(LoginRequiredException.class, () -> f.simpleComplete(null, "s", "u", 10));
        assertEquals("provider:a", e.source());
    }

    @Test
    void anAuthenticatedProviderThatFailsWith401Or5xxFollowsTheNormalFallback() {
        for (String failure : List.of("HTTP 401 unauthorized after refresh", "HTTP 503")) {
            FallbackModelClient f = new FallbackModelClient(List.of(
                    new FallbackModelClient.Candidate("a", () -> failing(failure), c -> true),
                    new FallbackModelClient.Candidate("b", () -> ok("from-b"), c -> true)));
            assertEquals("from-b", f.simpleComplete(null, "s", "u", 10));
        }
    }

    @Test
    void theErrorOfAnAuthenticatedProviderWinsOverTheConnectPromptOfASkippedOne() {
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> failing("a down"), c -> true),
                new FallbackModelClient.Candidate("b", () -> ok("y"), c -> false)));
        ModelException e = assertThrows(ModelException.class, () -> f.simpleComplete(null, "s", "u", 10));
        assertEquals("a down", e.getMessage());
    }

    @Test
    void aCredentialRevokedMeanwhileMovesOnAndKeepsTheFirstPrompt() {
        ModelClient revoked = mock(ModelClient.class);
        when(revoked.simpleComplete(any(), any(), any(), anyInt())).thenThrow(new LoginRequiredException("provider:a"));
        FallbackModelClient f = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> revoked, c -> true),
                new FallbackModelClient.Candidate("b", () -> ok("y"), c -> false)));
        LoginRequiredException e = assertThrows(LoginRequiredException.class, () -> f.simpleComplete(null, "s", "u", 10));
        assertEquals("provider:a", e.source());
    }

    @Test
    void catalogChainsProvidersByOrder() {
        ProviderSettings a = new ProviderSettings("a", "llamacpp", "http://localhost:1/v1", null, "m", null, null,
                null, null, null, null, null, null, null, 1, null, null, null, null, null, null, null, null, null, null, null, null);
        ProviderSettings b = new ProviderSettings("b", "llamacpp", "http://localhost:1/v1", null, "m", null, null,
                null, null, null, null, null, null, null, 2, null, null, null, null, null, null, null, null, null, null, null, null);
        ProviderSettings c = new ProviderSettings("c", "llamacpp", "http://localhost:1/v1", null, "m", null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        ProviderCatalog cat = new ProviderCatalog(List.of(a, b, c), new com.fasterxml.jackson.databind.ObjectMapper(), 100, org.kendar.llm.harness.auth.OAuthCredentialResolver.none());
        assertInstanceOf(FallbackModelClient.class, cat.client("a"));
        assertInstanceOf(FallbackModelClient.class, cat.client("c"));
        assertFalse(cat.client("b") instanceof FallbackModelClient);
    }
}
