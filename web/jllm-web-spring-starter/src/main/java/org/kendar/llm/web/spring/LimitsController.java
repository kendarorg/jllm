package org.kendar.llm.web.spring;

import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.limits.RateLimits;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** {@code GET /api/me/limits}: the limits of the caller's role and what is used of them now. */
@RestController
public class LimitsController {

    private final RateLimits limits;

    public LimitsController(RateLimits limits) {
        this.limits = limits;
    }

    @GetMapping("/api/me/limits")
    public Map<String, Object> mine(@RequestAttribute(value = Principal.ATTR, required = false) Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        return limits.view(user.id());
    }
}
