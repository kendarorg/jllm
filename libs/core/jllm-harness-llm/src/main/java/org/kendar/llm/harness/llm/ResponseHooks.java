package org.kendar.llm.harness.llm;

import java.net.http.HttpHeaders;

/**
 * Provider-specific reading of the HTTP responses of a model call, for clients of gateways that say more in the body
 * or the headers than the status code does. Called by {@link StreamingCall}.
 */
public interface ResponseHooks {

    /** Nothing provider-specific. */
    ResponseHooks NONE = new ResponseHooks() {
    };

    /**
     * Looks at an error response before the retry decision.
     *
     * @return the exception to throw at once, without any retry; null to apply the normal rules (status code,
     *         {@code retry-after})
     */
    default ModelException classify(int status, String body, HttpHeaders headers) {
        return null;
    }

    /**
     * Looks at an error a gateway reports inside a 200 response (an {@code error} object in the body, or an error
     * chunk of the stream), before it becomes a plain failure.
     *
     * @param json the whole body or chunk that carries the {@code error}
     * @return the exception to throw (not retried); null to apply the normal rules
     */
    default ModelException classifyOk(String json) {
        return null;
    }

    /** The headers of a successful (200) response, before its body is read. */
    default void onSuccess(HttpHeaders headers) {
    }
}
