package org.kendar.llm.web.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.Cookies;
import org.kendar.llm.web.commons.Gate;
import org.kendar.llm.web.commons.HealthApi;
import org.kendar.llm.web.commons.WebAuthentication;
import org.kendar.llm.web.commons.limits.RateLimits;
import org.kendar.llm.web.commons.limits.RoleLimits;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The 429 format of the gate and the exemption of the health probes, through the real interceptors. */
class RateLimitHttpTest {

    private record Person(String id, boolean admin) implements Principal {
    }

    private static MockMvc mvc(RateLimits limits) {
        WebAuthentication auth = new WebAuthentication() {
            @Override
            public Optional<Principal> current(Cookies cookies) {
                return Optional.of(new Person("alice", false));
            }

            @Override
            public Set<String> openPaths() {
                return Set.of();
            }
        };
        Gate gate = new Gate(auth, (u, c) -> true, null, limits, org.kendar.llm.web.commons.MaintenanceState.none());
        ObjectMapper mapper = new ObjectMapper();
        HealthApi health = new HealthApi(List.of(new HealthApi.Check("store", () -> null)), Duration.ofSeconds(2));
        return MockMvcBuilders.standaloneSetup(new HealthController(health), new LimitsController(limits))
                .setControllerAdvice(new ApiExceptionAdvice())
                .addMappedInterceptors(new String[]{"/api/**"}, new ApiInterceptor(gate, auth, mapper, false, true, null))
                .build();
    }

    private static RateLimits perMinute(long n) {
        return new RateLimits(id -> new RoleLimits(n, 0, 0, 0, 0, 0, 0), id -> 0, id -> 0, null,
                new org.kendar.llm.web.commons.limits.InMemoryRateLimiter(Clock.systemUTC()),
                new org.kendar.llm.web.commons.limits.LocalUsageLedger(Clock.systemUTC()), 0);
    }

    @Test
    void theRequestOverTheLimitIs429WithTheBodyAndRetryAfter() throws Exception {
        MockMvc m = mvc(perMinute(2));
        m.perform(get("/api/me/limits")).andExpect(status().isOk());
        m.perform(get("/api/me/limits")).andExpect(status().isOk());
        m.perform(get("/api/me/limits")).andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error").value("rate_limited"))
                .andExpect(jsonPath("$.limit").value("requestsPerMinute"))
                .andExpect(jsonPath("$.retryAfter").isNumber());
    }

    @Test
    void theHealthProbesAreNeverCounted() throws Exception {
        MockMvc m = mvc(perMinute(1));
        m.perform(get("/api/me/limits")).andExpect(status().isOk());
        m.perform(get("/api/me/limits")).andExpect(status().isTooManyRequests());
        for (int i = 0; i < 10; i++) {
            m.perform(get("/api/health/live")).andExpect(status().isOk());
            m.perform(get("/api/health/ready")).andExpect(status().isOk());
        }
    }
}
