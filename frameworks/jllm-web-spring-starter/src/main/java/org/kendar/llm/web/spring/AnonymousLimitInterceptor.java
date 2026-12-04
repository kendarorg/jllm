package org.kendar.llm.web.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.kendar.llm.web.commons.ClientAddress;
import org.kendar.llm.web.commons.Gate;
import org.kendar.llm.web.commons.limits.RateLimits;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;

/**
 * The per address limit of the endpoints nobody is signed in for: sign-in, the OpenID Connect login and callback and
 * the OAuth callback ({@code jllm.web.rateLimit.anonymousPerMinute}). It comes on top of the sign-in lock-out.
 */
public class AnonymousLimitInterceptor implements HandlerInterceptor {

    private final RateLimits limits;
    private final ClientAddress addresses;
    private final ObjectMapper mapper;

    public AnonymousLimitInterceptor(RateLimits limits, ClientAddress addresses, ObjectMapper mapper) {
        this.limits = limits;
        this.addresses = addresses;
        this.mapper = mapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        var refusal = limits.anonymous(Requests.clientAddress(request, addresses));
        if (refusal == null) return true;
        return ApiInterceptor.Verdicts.apply(Gate.Decision.limited(refusal), response, mapper);
    }
}
