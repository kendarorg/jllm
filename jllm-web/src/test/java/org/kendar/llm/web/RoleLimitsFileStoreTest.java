package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.llm.LiteLlmLimits;
import org.kendar.llm.web.users.FileRoleRepository;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The model limits of a role survive the file role store. */
class RoleLimitsFileStoreTest {

    @TempDir
    Path dir;

    @Test
    void liteLlmLimitsOfARoleRoundTrip() throws Exception {
        ObjectMapper m = new ObjectMapper();
        var roles = new FileRoleRepository(dir, m);
        JsonNode limits = m.readTree("{\"max_budget\":12.5,\"budget_duration\":\"30d\",\"rpm_limit\":60,"
                + "\"tpm_limit\":100000,\"models\":[\"gpt-4.1\"],\"team_id\":\"t1\"}");
        LiteLlmLimits.parse(limits);
        roles.save(new Role("limited", List.of("*"), false, "ask", false, Map.of(), Map.of("litellm", limits)));
        Role got = new FileRoleRepository(dir, m).find("limited").orElseThrow();
        assertEquals(limits, got.settings().get("litellm"));
        assertEquals(60, LiteLlmLimits.of(got.settings(), LiteLlmLimits.NONE).rpmLimit());
    }
}
