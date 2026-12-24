package org.kendar.llm.web.spring;

import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.plugins.PluginSettingsApi;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** The settings of the plugins, for the administrators, the roles and the signed-in user. The gates have run. */
@RestController
public class PluginSettingsController {

    private final PluginSettingsApi settings;

    public PluginSettingsController(PluginSettingsApi settings) {
        this.settings = settings;
    }

    @GetMapping("/api/admin/plugins")
    public Map<String, Object> list() {
        return settings.list();
    }

    @GetMapping("/api/admin/plugins/_role-order")
    public Map<String, Object> roleOrder() {
        return settings.roleOrder();
    }

    @PutMapping("/api/admin/plugins/_role-order")
    public Map<String, Object> putRoleOrder(@RequestBody(required = false) Map<String, Object> body) {
        return settings.putRoleOrder(body);
    }

    @PutMapping("/api/admin/plugins/{id}")
    public Map<String, Object> put(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return settings.put(id, body);
    }

    @GetMapping("/api/admin/roles/{role}/plugins")
    public Map<String, Object> role(@PathVariable String role) {
        return settings.role(role);
    }

    @PutMapping("/api/admin/roles/{role}/plugins/{id}")
    public Map<String, Object> putRole(@PathVariable String role, @PathVariable String id,
                                       @RequestBody(required = false) Map<String, Object> body) {
        return settings.putRole(role, id, body);
    }

    @GetMapping("/api/me/plugins")
    public Map<String, Object> mine(@RequestAttribute(value = Principal.ATTR, required = false) Principal user) {
        return settings.mine(user);
    }

    @PutMapping("/api/me/plugins/{id}")
    public Map<String, Object> putMine(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body,
                                       @RequestAttribute(value = Principal.ATTR, required = false) Principal user) {
        return settings.putMine(id, body, user);
    }
}
