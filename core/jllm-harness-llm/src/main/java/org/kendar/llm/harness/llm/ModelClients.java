package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.ServiceLoader;

/** Factory of the {@link ModelClient}s, by the {@link ModelClientProvider}s on the classpath. */
public final class ModelClients {

    private ModelClients() {
    }

    private static final List<ModelClientProvider> PROVIDERS = load();

    private static List<ModelClientProvider> load() {
        List<ModelClientProvider> out = new ArrayList<>();
        ServiceLoader.load(ModelClientProvider.class, ModelClients.class.getClassLoader()).forEach(out::add);
        out.sort(Comparator.comparingInt(ModelClientProvider::order));
        return List.copyOf(out);
    }

    /**
     * The client for {@code settings.name()}: {@code anthropic}, {@code openaigpt62} for the OpenAI Responses API, or
     * any other name for an OpenAI-compatible endpoint (openai, qwen, llamacpp, ollama, ...).
     */
    public static ModelClient from(LlmSettings settings, ObjectMapper mapper) {
        String name = settings.name() == null ? "" : settings.name().trim().toLowerCase(Locale.ROOT);
        for (ModelClientProvider p : PROVIDERS) {
            if (p.supports(name)) return p.create(settings, mapper);
        }
        throw new IllegalStateException("No ModelClientProvider supports '" + name + "'");
    }

    /** Local server: no key, long timeout (a model may need to load first), few retries. */
    public static LlmSettings ollamaSettings(String baseUrl, String model) {
        return new LlmSettings("ollama", baseUrl, "", model, 8192, 2, 1800, 1800, false, false, false, 0, false);
    }
}
