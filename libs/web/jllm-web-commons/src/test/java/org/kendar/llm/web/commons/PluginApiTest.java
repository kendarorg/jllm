package org.kendar.llm.web.commons;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.WebPluginHost;
import org.kendar.llm.web.commons.plugins.PluginApi;

import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.plugin.MemoryPluginStorage;
import org.kendar.llm.harness.plugin.WebPlugin;
import org.kendar.llm.harness.plugin.WebResponse;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PluginApiTest {

    private static PluginApi api() {
        ServiceRegistry services = new ServiceRegistry();
        return new PluginApi(new WebPluginHost(services, (PluginStorages) null, null));
    }

    @Test
    void nobodyIs401() {
        ApiException e = assertThrows(ApiException.class,
                () -> api().handle("x", "GET", "/a", Map.of(), null, null));
        assertEquals(401, e.status());
    }

    @Test
    void aStreamOfAnUnknownPluginIs404() {
        ApiException e = assertThrows(ApiException.class,
                () -> api().events("x", new Fixtures.User("alice", false), new Fixtures.RecordingSink()));
        assertEquals(404, e.status());
    }

    /** A plugin that answers the roles it was handed. */
    private static PluginApi rolesApi() {
        WebPluginHost host = new WebPluginHost(new ServiceRegistry(), id -> new MemoryPluginStorage(),
                Fixtures.MAPPER.createObjectNode().set("rolesprobe", Fixtures.MAPPER.createObjectNode().put("enabled", true)));
        host.load(List.of(new WebPlugin() {
            public String id() {
                return "rolesprobe";
            }

            public org.kendar.llm.harness.plugin.PluginDescriptor describe() {
                return org.kendar.llm.harness.plugin.PluginDescriptor.of("Answers the roles.");
            }

            public void install(org.kendar.llm.harness.plugin.WebContext c) {
                c.route("GET", "/roles", r -> {
                    var a = Fixtures.MAPPER.createArrayNode();
                    new TreeSet<>(r.roles()).forEach(a::add);
                    return WebResponse.ok(a);
                });
            }
        }));
        return new PluginApi(host);
    }

    private static Set<String> rolesOf(org.kendar.llm.harness.identity.Principal p) {
        Set<String> out = new TreeSet<>();
        rolesApi().handle("rolesprobe", "GET", "/roles", Map.of(), null, p).body().forEach(n -> out.add(n.asText()));
        return out;
    }

    @Test
    void pluginsSeeTheRoleOfTheUser() {
        assertEquals(Set.of("finance"), rolesOf(new User("ann", "Ann", "finance", null)));
        assertEquals(Set.of("admin"), rolesOf(new User("root", "Root", "admin", null)));
        assertEquals(Set.of("admin"), rolesOf(new Fixtures.User("root", true)));
        assertEquals(Set.of(), rolesOf(new Fixtures.User("bob", false)));
    }
}
