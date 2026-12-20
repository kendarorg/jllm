package org.kendar.llm.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.auth.OAuthCredentialResolver;
import org.kendar.llm.harness.llm.ModelPricing;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.llm.ThinkingLevel;
import org.kendar.llm.harness.settings.HarnessSettings;

import java.util.Map;
import java.util.function.Function;

/** Picks the model provider from {@code --provider}, the settings list and the session overrides. */
final class ProviderChooser {

    /**
     * The provider of the command line: the name it is known by and the session-only entry, if any. The harness builds
     * its client in its own catalog, which resolves the credentials of the user of each call.
     */
    record ProviderChoice(String name, ProviderSettings session) {
    }

    static final String NO_PROVIDER =
            "no provider configured: use --provider <name> or set defaultProvider in settings";

    private ProviderChooser() {
    }

    /**
     * {@code --provider} picks a provider of the settings list (or a built-in). {@code --model}, {@code --base-url},
     * {@code --api-key}, {@code --temperature} and {@code --thinking} (minimal | low | medium | high) override it for this session only; with an unknown provider name, or {@code --model}
     * alone, they define a {@code custom} entry that is never written to the settings file.
     *
     * @param ask answers a question with one line (null when the input ended); null = nobody to ask. A new custom
     *            entry asks for its four prices (USD per 1M tokens), which an empty answer skips
     */
    static ProviderChoice choose(Map<String, String> a, HarnessSettings settings, ObjectMapper mapper, int maxTokens,
                                 Function<String, String> ask) {
        ProviderCatalog catalog = new ProviderCatalog(settings.providers(), mapper, maxTokens, OAuthCredentialResolver.none());
        String name = a.containsKey("provider") ? a.get("provider") : settings.defaultProvider();
        if (name == null) {
            java.util.List<String> configured = catalog.names();
            if (configured.size() == 1) name = configured.get(0);
            else if (ask != null && !configured.isEmpty()) name = pick(configured, ask);
            if (name == null) {
                if (!a.containsKey("base-url")) throw new IllegalArgumentException(NO_PROVIDER);
                name = "custom";
            }
        }
        ProviderSettings base = catalog.find(name);
        ThinkingLevel thinking = ThinkingLevel.parse(a.get("thinking"));
        Double temperature = CliArgs.temperature(a);
        boolean overrides = a.containsKey("model") || a.containsKey("base-url") || a.containsKey("api-key")
                || thinking != null || temperature != null;
        if (base != null && !overrides) return new ProviderChoice(base.name(), null);
        boolean fromFlag = a.containsKey("provider");
        // a stored default naming an unknown provider is a configuration error, never a session entry
        if (base == null && (!fromFlag && settings.defaultProvider() != null
                || !a.containsKey("base-url") && !a.containsKey("model"))) {
            throw new IllegalArgumentException("Unknown provider '" + name + "' (known: "
                    + String.join(", ", catalog.names()) + "; built-in: " + String.join(", ", ProvidersCommand.BUILT_INS)
                    + ")" + (fromFlag ? "; give --base-url and --model to define a session entry"
                    : "; fix defaultProvider in settings or use --provider"));
        }
        ProviderSettings from = base != null ? base : new ProviderSettings(name, "openai", null, null, null,
                maxTokens, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                ask == null ? null : askPricing(ask), null, null, null);
        catalog.setCustom(from.overridden(a.get("api-key"), a.get("base-url"), a.get("model"), maxTokens)
                .withThinking(thinking).withTemperature(temperature));
        return new ProviderChoice(ProviderCatalog.CUSTOM, catalog.find(ProviderCatalog.CUSTOM));
    }

    /** Asks which of the configured providers to use; null when the input ended or the answer is empty. */
    private static String pick(java.util.List<String> configured, Function<String, String> ask) {
        String line = ask.apply("No default provider. Choose one (" + String.join(", ", configured) + "): ");
        if (line == null || line.isBlank()) return null;
        String answer = line.strip();
        return configured.stream().filter(n -> n.equalsIgnoreCase(answer)).findFirst().orElse(null);
    }

    /** The prices of a new custom entry; null when skipped (an empty answer, or the input ended). */
    static ModelPricing askPricing(Function<String, String> ask) {
        String[] labels = {"input", "output", "cache read", "cache write", "reasoning"};
        Double[] v = new Double[labels.length];
        for (int i = 0; i < labels.length; i++) {
            while (true) {
                String line = ask.apply("Price per 1M tokens in USD, " + labels[i]
                        + " (empty to skip" + (i == 0 ? " the prices" : "") + "): ");
                if (line == null || line.isBlank()) {
                    if (i == 0) return null;
                    break;
                }
                try {
                    v[i] = PriceCommand.parsePrice(line);
                    break;
                } catch (IllegalArgumentException e) {
                    System.err.println("error: " + e.getMessage());
                }
            }
        }
        ModelPricing p = ModelPricing.fromPerMillion(v[0], v[1], v[2], v[3], v[4]);
        return p.isEmpty() ? null : p;
    }
}
