package org.kendar.llm.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.auth.OAuthCredentialResolver;
import org.kendar.llm.harness.llm.LimitedModelClient;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelSwitch;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.llm.ProviderNames;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.settings.HarnessSettings;

/**
 * Resolves the models: the provider catalog (built with the credential resolver, so every provider authenticates the
 * user of each call), the switchable main client with the parallelism limit around it, and the fast client.
 */
final class ModelAssembler {

    /**
     * @param client the client the loop uses: switchable, and limited when {@code maxParallel} is above zero
     * @param fast   the client of the helper calls: the one injected, else the provider marked {@code fast}; null
     *               when there is none (the main model then does them)
     */
    record Models(ModelClient client, ModelClient fast, ProviderCatalog providers, ModelSwitch modelSwitch,
                  ModelSwitch fastSwitch, int maxParallel) {
    }

    private ModelAssembler() {
    }

    /**
     * @param injected         a client built by the host; null: the active provider, else the default provider, is built
     *                         by the catalog
     * @param injectedProvider the provider {@code injected} comes from, or the one to build when none is injected
     * @param injectedFast     a helper client built by the host; null: the provider marked {@code fast}, if any
     * @param noProviderMessage when no client, active provider or default provider exists: null throws; else the
     *                         harness starts and every model call fails with this message
     * @throws IllegalArgumentException when two providers are marked {@code fast} or a provider is unknown
     */
    static Models assemble(HarnessSettings settings, HarnessConfig config, ObjectMapper mapper,
                           ModelClient injected, ModelClient injectedFast, String injectedProvider,
                           ProviderSettings sessionProvider, OAuthCredentialResolver credentials,
                           org.kendar.llm.harness.HarnessMetrics metrics, String noProviderMessage) {
        ProviderCatalog providers = new ProviderCatalog(settings.providers(), mapper, config.maxTokens(), credentials);
        providers.onCredentialUse(metrics::credential);
        if (sessionProvider != null) providers.setCustom(sessionProvider);
        ModelClient client = injected;
        String activeProvider = injectedProvider;
        if (client == null && activeProvider != null) {
            client = providers.client(activeProvider);
        } else if (client == null && settings.defaultProvider() != null) {
            client = providers.client(settings.defaultProvider());
            activeProvider = settings.defaultProvider();
        }
        if (client == null && noProviderMessage != null) client = ModelSwitch.none(noProviderMessage);
        if (client == null) throw new IllegalStateException("modelClient is required");
        ProviderSettings active = providers.find(activeProvider);
        ModelSwitch modelSwitch = new ModelSwitch(client, activeProvider, active == null ? null : active.contextTokens());
        client = modelSwitch;
        // the fake provider's state is shared and consumed in call order: nothing runs in parallel with it
        boolean fake = ProviderNames.FAKE.equals(activeProvider) || (active != null && ProviderNames.FAKE.equals(active.type()));
        int maxParallel = fake ? 1 : settings.maxParallel();
        if (maxParallel > 0) client = new LimitedModelClient(client, maxParallel);
        ProviderSettings fastProvider = providers.fastProvider();
        // the client of a fast provider is switchable, so a reload of the providers can replace it
        ModelSwitch fastSwitch = injectedFast != null || fastProvider == null ? null
                : new ModelSwitch(providers.client(fastProvider), fastProvider.name(), fastProvider.contextTokens());
        ModelClient fast = injectedFast != null ? injectedFast : fastSwitch;
        return new Models(client, fast, providers, modelSwitch, fastSwitch, maxParallel);
    }
}
