package org.kendar.llm.harness.llm;

/** The main model client, replaceable at runtime: new runs use the client set by the last {@link #switchTo}. */
public final class ModelSwitch implements ModelClient {

    private volatile ModelClient current;
    private volatile String name;
    private volatile Integer contextTokens;

    /** The main client of a harness started without any provider: every call fails with the host's message. */
    private record None(String message) implements ModelClient {
        @Override
        public ModelResponse complete(ModelRequest request) {
            throw new IllegalStateException(message);
        }

        @Override
        public String simpleComplete(String chatId, String system, String user, int maxTokens) {
            throw new IllegalStateException(message);
        }
    }

    /** A placeholder client for a harness started without any provider: every call fails with {@code message}. */
    public static ModelClient none(String message) {
        return new None(message);
    }

    /** Whether the current client is the {@link #none} placeholder (no provider was ever set). */
    public boolean isNone() {
        return current instanceof None;
    }

    public ModelSwitch(ModelClient initial, String name, Integer contextTokens) {
        this.current = initial;
        this.name = name;
        this.contextTokens = contextTokens;
    }

    /** @param contextTokens window of the new model, null if unknown */
    public void switchTo(ModelClient client, String name, Integer contextTokens) {
        this.current = client;
        this.name = name;
        this.contextTokens = contextTokens;
    }

    /** Name of the active provider, or null. */
    public String name() {
        return name;
    }

    public Integer contextTokens() {
        return contextTokens;
    }

    @Override
    public ModelResponse complete(ModelRequest request) {
        return current.complete(request);
    }

    @Override
    public ModelResponse complete(ModelRequest request, CancelToken cancel) {
        return current.complete(request, cancel);
    }

    @Override
    public ModelResponse stream(ModelRequest request, CancelToken cancel, StreamListener listener) {
        return current.stream(request, cancel, listener);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
        return current.simpleComplete(chatId, system, user, maxTokens);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, Double temperature,
                                 java.util.function.Consumer<Usage> usageSink) {
        return current.simpleComplete(chatId, system, user, maxTokens, temperature, usageSink);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens,
                                 java.util.function.Consumer<Usage> usageSink) {
        return current.simpleComplete(chatId, system, user, maxTokens, usageSink);
    }
}
