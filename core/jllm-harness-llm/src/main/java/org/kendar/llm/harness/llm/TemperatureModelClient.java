package org.kendar.llm.harness.llm;

/** Fills in a default sampling temperature on requests that carry none. */
public final class TemperatureModelClient implements ModelClient {

    private final ModelClient delegate;
    private final double temperature;

    public TemperatureModelClient(ModelClient delegate, double temperature) {
        if (temperature < 0 || temperature > 2) throw new IllegalArgumentException("temperature must be 0 to 2");
        this.delegate = delegate;
        this.temperature = temperature;
    }

    private ModelRequest apply(ModelRequest r) {
        return r.temperature() != null ? r : r.withTemperature(temperature);
    }

    @Override
    public ModelResponse complete(ModelRequest request) {
        return delegate.complete(apply(request));
    }

    @Override
    public ModelResponse complete(ModelRequest request, CancelToken cancel) {
        return delegate.complete(apply(request), cancel);
    }

    @Override
    public ModelResponse stream(ModelRequest request, CancelToken cancel, StreamListener listener) {
        return delegate.stream(apply(request), cancel, listener);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
        return delegate.simpleComplete(chatId, system, user, maxTokens);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, Double temperature,
                                 java.util.function.Consumer<Usage> usageSink) {
        return delegate.simpleComplete(chatId, system, user, maxTokens, temperature, usageSink); // the explicit value wins
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens,
                                 java.util.function.Consumer<Usage> usageSink) {
        return delegate.simpleComplete(chatId, system, user, maxTokens, usageSink);
    }
}
