package org.kendar.llm.web.spring;

import org.kendar.llm.web.commons.limits.RateLimits;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.Cookies;
import org.kendar.llm.web.commons.Gate;
import org.kendar.llm.web.commons.HealthApi;
import org.kendar.llm.web.commons.WebAuthentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The probes through the real interceptors: anonymous access, 503 without detail, admin-only detail. */
class HealthControllerTest {

    private record Person(String id, boolean admin) implements Principal {
    }

    private static MockMvc mvc(boolean healthy, Principal signedIn) {
        HealthApi.Check store = new HealthApi.Check("store", () -> null);
        HealthApi.Check docker = new HealthApi.Check("docker", () -> {
            if (!healthy) throw new IOException("tcp://10.1.2.3:2376 refused");
            return null;
        });
        HealthApi api = new HealthApi(List.of(store, docker), Duration.ofSeconds(2));
        WebAuthentication auth = new WebAuthentication() {
            @Override
            public Optional<Principal> current(Cookies cookies) {
                return Optional.ofNullable(signedIn);
            }

            @Override
            public Set<String> openPaths() {
                return Set.of();
            }
        };
        Gate gate = new Gate(auth, (u, c) -> true, null, RateLimits.NONE, org.kendar.llm.web.commons.MaintenanceState.none());
        ObjectMapper mapper = new ObjectMapper();
        return MockMvcBuilders.standaloneSetup(new HealthController(api))
                .addMappedInterceptors(new String[]{"/api/**"},
                        new ApiInterceptor(gate, auth, mapper, false, true, null))
                .addMappedInterceptors(new String[]{"/api/admin/**"}, new AdminInterceptor(gate, auth, mapper))
                .build();
    }

    @Test
    void liveAndReadyAreAnonymous() throws Exception {
        MockMvc m = mvc(true, null);
        m.perform(get("/api/health/live")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("up"));
        m.perform(get("/api/health/ready")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ready"));
    }

    @Test
    void notReadyIs503WithNoDetail() throws Exception {
        mvc(false, null).perform(get("/api/health/ready")).andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"status\":\"not-ready\"}", true));
    }

    @Test
    void adminDetailNeedsAnAdmin() throws Exception {
        mvc(false, null).perform(get("/api/admin/health")).andExpect(status().isUnauthorized());
        mvc(false, new Person("alice", false)).perform(get("/api/admin/health")).andExpect(status().isForbidden());
        mvc(false, new Person("root", true)).perform(get("/api/admin/health")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("not-ready"))
                .andExpect(jsonPath("$.checks[1].name").value("docker"))
                .andExpect(jsonPath("$.checks[1].status").value("down"))
                .andExpect(jsonPath("$.checks[1].error").value("tcp://10.1.2.3:2376 refused"))
                .andExpect(jsonPath("$.checks[0].durationMs").exists());
    }
}
