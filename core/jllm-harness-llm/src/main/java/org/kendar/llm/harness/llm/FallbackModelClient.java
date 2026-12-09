package org.kendar.llm.harness.llm;

import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.LoginRequiredException;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Tries the providers of a chain in order: when one fails (after its own retries) with a {@link ModelException}, the
 * next is tried and {@link FallbackNotice} told. Cancellations, context overflows and exhausted budgets are never retried on another provider.
 */
public final class FallbackModelClient implements ModelClient {

    /**
     * A provider of the chain; the client is created on first use.
     *
     * @param authenticates whether the user of a call (null: none) has a credential for it; a provider that does not
     *                      is skipped
     */
    public record Candidate(String name, Supplier<ModelClient> client, Predicate<HarnessPrincipal> authenticates) {
    }

    private final List<Candidate> chain;

    public FallbackModelClient(List<Candidate> chain) {
        if (chain.isEmpty()) throw new IllegalArgumentException("Empty provider chain");
        this.chain = List.copyOf(chain);
    }

    private interface Call<T> {
        T run(ModelClient c);
    }

    /**
     * The caller is read once per call, as the clients do. A provider the caller cannot authenticate is skipped; when
     * none can, the connect prompt of the first one is surfaced, never an error of the others.
     */
    private <T> T run(Call<T> call) {
        RuntimeException last = null;
        LoginRequiredException prompt = null;
        HarnessPrincipal caller = CallerScope.current();
        for (int i = 0; i < chain.size(); i++) {
            Candidate candidate = chain.get(i);
            if (!candidate.authenticates().test(caller)) {
                if (prompt == null) prompt = new LoginRequiredException("provider:" + candidate.name());
                continue;
            }
            try {
                if (i > 0) FallbackNotice.moved(candidate.name());
                return call.run(candidate.client().get());
            } catch (ModelCancelledException | StreamingCall.AfterFirstDelta e) {
                throw e;
            } catch (LoginRequiredException e) { // the credential was revoked meanwhile: the next provider may do
                if (prompt == null) prompt = e;
            } catch (ModelException e) {
                if (ModelException.isContextOverflow(e) || e instanceof ModelException.BudgetExceeded) throw e;
                last = e;
            } catch (IllegalArgumentException | IllegalStateException e) {
                // a fallback that cannot be built (missing key...) is skipped
                last = e;
            }
        }
        throw last != null ? last : prompt;
    }

    @Override
    public ModelResponse complete(ModelRequest request) {
        return run(c -> c.complete(request));
    }

    @Override
    public ModelResponse complete(ModelRequest request, CancelToken cancel) {
        return run(c -> c.complete(request, cancel));
    }

    /** Falls back only while nothing was streamed: a provider must not start over in the middle of shown text. */
    @Override
    public ModelResponse stream(ModelRequest request, CancelToken cancel, StreamListener listener) {
        boolean[] started = {false};
        StreamListener tracking = new StreamListener() {
            @Override
            public void onText(int block, String delta) {
                started[0] = true;
                listener.onText(block, delta);
            }

            @Override
            public void onThinking(int block, String delta) {
                started[0] = true;
                listener.onThinking(block, delta);
            }

            @Override
            public void onToolCall(int block, String id, String name, String argsDelta) {
                started[0] = true;
                listener.onToolCall(block, id, name, argsDelta);
            }

            @Override
            public void onReset() {
                started[0] = false;
                listener.onReset();
            }
        };
        return run(c -> {
            try {
                return c.stream(request, cancel, tracking);
            } catch (ModelException e) {
                if (started[0] && !(e instanceof ModelCancelledException)) {
                    throw new StreamingCall.AfterFirstDelta(e.getMessage(), e);
                }
                throw e;
            }
        });
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
        return run(c -> c.simpleComplete(chatId, system, user, maxTokens));
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, Double temperature,
                                 Consumer<Usage> usageSink) {
        return run(c -> c.simpleComplete(chatId, system, user, maxTokens, temperature, usageSink));
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, Consumer<Usage> usageSink) {
        return run(c -> c.simpleComplete(chatId, system, user, maxTokens, usageSink));
    }
}
