package org.kendar.llm.harness.llm;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.settings.OAuthSettings;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Validation matrix of the provider authentication settings. */
class ProviderSettingsAuthTest {

    private static OAuthSettings oauth(String flow, String tokenUrl, String issuer, Boolean perUser) {
        return new OAuthSettings(flow, issuer, null, tokenUrl, null, "cid", null, null, null, perUser, null, null, null);
    }

    private static ProviderSettings p(String userAuth, OAuthSettings oauth, Boolean fallback, String apiKey) {
        return new ProviderSettings("work", "llamacpp", null, apiKey, null, null, null, null, null, null, null, null, null,
                null, null, null, null, userAuth, oauth, fallback, null, null, null, null, null, null, null);
    }

    private static String error(Runnable r) {
        return assertThrows(IllegalArgumentException.class, r::run).getMessage();
    }

    @Test
    void defaultsAreTheGlobalKeyOnly() {
        ProviderSettings s = p(null, null, null, "k");
        assertFalse(s.perUser());
        assertFalse(s.isFast());
        assertEquals(Map.of(), s.headers());
        assertEquals("provider:work", s.source());
    }

    @Test
    void userAuthTokenAndOauthAreAccepted() {
        assertTrue(p("token", null, null, null).perUser());
        assertTrue(p("OAuth ", oauth(null, "http://x/token", null, null), null, null).perUser());
    }

    @Test
    void unknownUserAuthIsRejected() {
        assertTrue(error(() -> p("password", null, null, null)).contains("unknown userAuth"));
    }

    @Test
    void oauthIsRequiredForOauthAndRejectedOtherwise() {
        assertTrue(error(() -> p("oauth", null, null, null)).contains("needs an oauth block"));
        assertTrue(error(() -> p("token", oauth(null, "http://x/token", null, null), null, null))
                .contains("only allowed with userAuth oauth"));
        assertTrue(error(() -> p(null, oauth(null, "http://x/token", null, null), null, null))
                .contains("only allowed with userAuth oauth"));
    }

    @Test
    void clientCredentialsIsAcceptedAndPerUserFalseIsRejected() {
        assertTrue(p("oauth", oauth("client_credentials", "http://x/token", null, null), null, null).perUser());
        assertTrue(error(() -> p("oauth", oauth(null, "http://x/token", null, false), null, null))
                .contains("perUser"));
        assertTrue(error(() -> p("oauth", oauth("client_credentials", "http://x/token", null, true), null, null))
                .contains("perUser"));
    }

    @Test
    void oauthNeedsAnEndpointSource() {
        assertTrue(error(() -> p("oauth", oauth(null, null, null, null), null, null)).contains("tokenUrl or an issuer"));
        assertNotNull(p("oauth", oauth(null, null, "http://x/issuer", null), null, null));
    }

    @Test
    void fallbackNeedsAGlobalKey() {
        assertTrue(error(() -> p("token", null, true, null)).contains("allowGlobalFallback"));
        assertTrue(error(() -> p("token", null, true, " ")).contains("allowGlobalFallback"));
        assertTrue(p("token", null, true, "k").allowGlobalFallback());
        assertNotNull(p("token", null, false, null));
    }

    @Test
    void fallbackWithOauthNeedsNoGlobalKey() {
        OAuthSettings code = oauth(null, "http://x/token", null, null);
        assertTrue(p("oauth", code, true, null).allowGlobalFallback());
        assertTrue(p("oauth", code, true, "k").allowGlobalFallback());
        assertTrue(p("oauth", oauth("client_credentials", "http://x/token", null, null), true, null)
                .allowGlobalFallback());
    }

    @Test
    void oauthSettingsErrorsNameTheProvider() {
        assertTrue(error(() -> p("oauth", oauth("magic", "http://x/token", null, null), null, null))
                .startsWith("Provider 'work':"));
    }
}
