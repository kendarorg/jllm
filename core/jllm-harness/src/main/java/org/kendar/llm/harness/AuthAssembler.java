package org.kendar.llm.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.auth.CredentialResolver;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.Identity;
import org.kendar.llm.harness.auth.OAuthLogin;
import org.kendar.llm.harness.auth.OAuthSources;
import org.kendar.llm.harness.auth.TokenStore;
import org.kendar.llm.harness.auth.TokenStores;
import org.kendar.llm.harness.auth.UserPolicyResolver;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.session.ChatSessionService;
import org.kendar.llm.harness.settings.HarnessSettings;

import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.TreeMap;
import java.util.function.Function;

/** Builds the token store, the OAuth sources and the identity of a harness. */
final class AuthAssembler {

    /**
     * The token store, the http client and the OAuth sources: built before the model providers, whose per-user
     * credentials they resolve.
     */
    record Sources(TokenStore tokenStore, HttpClient http, OAuthSources oauth, boolean multiUser) {
    }

    /** What the external sources need; the {@link HarnessAuth} facade is completed once they and the service exist. */
    record Auth(TokenStore tokenStore, OAuthSources oauth, Identity identity, boolean multiUser, HttpClient http) {
    }

    private AuthAssembler() {
    }

    static Sources sources(HarnessSettings settings, TokenStore explicitStore, Path tokenStoreDir, boolean multiUser,
                           ObjectMapper mapper) {
        TokenStore tokenStore = explicitStore != null ? explicitStore
                : TokenStores.create(settings.tokenStore(), multiUser, tokenStoreDir, System::getenv);
        HttpClient http = HttpClient.newHttpClient();
        return new Sources(tokenStore, http, OAuthSources.from(settings.restApis(), settings.mcpServers(), settings.providers(), tokenStore, http, mapper, multiUser),
                multiUser);
    }

    static Auth assemble(Sources sources, CredentialResolver credentials, UserPolicyResolver userPolicies,
                         Function<String, HarnessPrincipal> principalDirectory, ChatSessionService sessions,
                         org.kendar.llm.harness.auth.BudgetGuard budget) {
        OAuthSources oauth = sources.oauth();
        // the OAuth header wins over the embedder's (settings headers < user file headers < OAuth)
        CredentialResolver resolver = oauth.resolver().isEmpty() ? credentials
                : CredentialResolver.chain(credentials, oauth.resolver());
        Identity identity = new Identity(resolver, userPolicies, principalDirectory,
                chatId -> sessions.find(chatId).map(ChatSessionData::principal).orElse(null)).withBudget(budget);
        return new Auth(sources.tokenStore(), oauth, identity, sources.multiUser(), sources.http());
    }

    /** The logins discovered as services; {@link HarnessAuth#logins()} adds those of the settings, as they are now. */
    static Map<String, OAuthLogin> discoveredLogins() {
        Map<String, OAuthLogin> found = new TreeMap<>();
        for (OAuthLogin l : ServiceLoader.load(OAuthLogin.class)) found.put(l.name(), l);
        return found;
    }
}
