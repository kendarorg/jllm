package org.kendar.llm.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.web.commons.admin.ProviderAdminApi;
import org.kendar.llm.web.config.RemoteFileConfigProvider;
import org.kendar.llm.web.spring.ProviderAdminController;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The provider test, default and order endpoints are behind the admin gate and work for an admin. */
class ProviderAdminAuthTest {

    @TempDir
    Path dir;

    @Test
    void onlyAdminsReachTheNewEndpoints() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        var config = new RemoteFileConfigProvider(dir.resolve("config"), new ObjectMapper(), f.skills);
        MockMvc mvc = f.mvcWith(List.of(new ProviderAdminController(new ProviderAdminApi(config, f.settingsSink, f.harness, f.users, org.kendar.llm.cluster.Cluster.memory()))));
        Cookie rita = f.signIn("rita");
        Cookie admin = f.signIn("admin");

        for (String[] call : new String[][]{{"POST", "/api/admin/providers/x/test"}, {"GET", "/api/admin/providers/_default"},
                {"PUT", "/api/admin/providers/_default"}, {"PUT", "/api/admin/providers/_order"}}) {
            var anon = request(call);
            mvc.perform(anon).andExpect(status().isUnauthorized());
            mvc.perform(request(call).cookie(rita)).andExpect(status().isForbidden());
        }

        mvc.perform(post("/api/admin/providers/x/test").cookie(admin)).andExpect(status().isNotFound());
        mvc.perform(put("/api/admin/providers/_order").cookie(admin).contentType("application/json")
                .content("{\"names\":\"a\"}")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/admin/providers/_order").cookie(admin).contentType("application/json")
                .content("{\"names\":[]}")).andExpect(status().isOk());
        mvc.perform(put("/api/admin/providers/_default").cookie(admin).contentType("application/json")
                .content("{\"name\":\"ollama\"}")).andExpect(status().isOk());
        assertEquals("ollama", f.settingsSink.get("defaultProvider").orElseThrow().asText());
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(String[] call) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .request(org.springframework.http.HttpMethod.valueOf(call[0]), call[1])
                .contentType("application/json").content("{}");
    }
}
