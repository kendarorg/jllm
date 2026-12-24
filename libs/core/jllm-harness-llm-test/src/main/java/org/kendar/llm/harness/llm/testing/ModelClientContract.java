package org.kendar.llm.harness.llm.testing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every HTTP model client does the same way, whatever its wire format: a text answer, retries on 429 and 5xx
 * (up to the configured count), none on 400, and the key sent to the server. A client's test extends it and gives the
 * endpoint path, a minimal 200 body carrying {@code "ok"}, and a client pointed at the {@link FakeLlmServer}.
 */
public abstract class ModelClientContract {

    protected FakeLlmServer server;

    /** Path the client posts to, e.g. {@code /v1/chat/completions}. */
    protected abstract String path();

    /** A 200 body of this wire format whose answer text is {@code ok}. */
    protected abstract String okBody();

    /** A client for the server with the key and retry count (backoff kept tiny); sends {@code key} as credential. */
    protected abstract ModelClient newClient(String baseUrl, String key, int maxRetries);

    @BeforeEach
    void startServer() {
        server = new FakeLlmServer(path()).okBody(okBody());
    }

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    void returnsTheText() {
        assertEquals("ok", newClient(server.url(), "k-123", 0).simpleComplete(null, "s", "u", 16));
        assertEquals(1, server.calls());
    }

    @Test
    void sendsTheKey() {
        newClient(server.url(), "k-123", 0).simpleComplete(null, "s", "u", 16);
        String sent = server.authorizationHeaders().get(0) + "|" + server.apiKeyHeaders().get(0);
        assertTrue(sent.contains("k-123"), sent);
    }

    @Test
    void retriesOn429And5xxThenSucceeds() {
        server.statuses(429, 503, 200);
        assertEquals("ok", newClient(server.url(), "k", 3).simpleComplete(null, "s", "u", 16));
        assertEquals(3, server.calls());
    }

    @Test
    void givesUpAfterMaxRetries() {
        server.statuses(500);
        assertThrows(ModelException.class, () -> newClient(server.url(), "k", 2).simpleComplete(null, "s", "u", 16));
        assertEquals(3, server.calls());
    }

    @Test
    void doesNotRetryOn400() {
        server.statuses(400);
        assertThrows(ModelException.class, () -> newClient(server.url(), "k", 5).simpleComplete(null, "s", "u", 16));
        assertEquals(1, server.calls());
    }
}
