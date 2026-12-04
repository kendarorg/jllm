package org.kendar.llm.web.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.web.commons.ClientAddress;
import org.kendar.llm.web.commons.Gate;
import org.kendar.llm.web.commons.WebAuthentication;
import org.kendar.llm.web.commons.auth.OidcApi;
import org.kendar.llm.web.commons.OAuthApi;
import org.kendar.llm.web.commons.limits.RateLimits;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Registers the {@link ApiInterceptor} on {@code /api/**}, the {@link AdminInterceptor} on {@code /api/admin/**} and
 * the {@link AnonymousLimitInterceptor} on the sign-in endpoints.
 */
class WebConfig implements WebMvcConfigurer {

    /** The endpoints a per address limit covers (nobody is signed in there). */
    static final String[] ANONYMOUS_PATHS = {"/api/login", OidcApi.LOGIN, OidcApi.CALLBACK, OAuthApi.CALLBACK};

    private final ApiInterceptor api;
    private final AdminInterceptor admin;
    private final AnonymousLimitInterceptor anonymous;

    WebConfig(Gate gate, WebAuthentication authentication, ObjectMapper mapper, boolean enforceOnLoopback,
              boolean boundToLoopback, String publicUrl, RateLimits limits, ClientAddress addresses) {
        this.api = new ApiInterceptor(gate, authentication, mapper, enforceOnLoopback, boundToLoopback, publicUrl);
        this.admin = new AdminInterceptor(gate, authentication, mapper);
        this.anonymous = new AnonymousLimitInterceptor(limits, addresses, mapper);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(anonymous).addPathPatterns(ANONYMOUS_PATHS).order(0);
        registry.addInterceptor(api).addPathPatterns("/api/**");
        registry.addInterceptor(admin).addPathPatterns("/api/admin/**");
    }
}
