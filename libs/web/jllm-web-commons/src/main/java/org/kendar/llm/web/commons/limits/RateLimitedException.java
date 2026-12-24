package org.kendar.llm.web.commons.limits;

import org.kendar.llm.web.commons.ApiException;

/** A limit was hit: HTTP 429, with the key of the limit and the seconds to wait (0 when waiting does not help). */
public class RateLimitedException extends ApiException {

    private final String limit;
    private final long retryAfter;

    public RateLimitedException(RateLimits.Refusal refusal) {
        super(429, refusal.message());
        this.limit = refusal.limit();
        this.retryAfter = refusal.retryAfter();
    }

    /** The key of the limit hit ({@code requestsPerMinute}, ...). */
    public String limit() {
        return limit;
    }

    public long retryAfter() {
        return retryAfter;
    }
}
