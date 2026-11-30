package org.kendar.llm.web.spring;

import org.kendar.llm.web.commons.admin.ProviderAdminApi;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** {@code /api/admin/providers}: the LLM providers and the state of their per-user credentials. The admin gate has run. */
@RestController
@RequestMapping("/api/admin/providers")
public class ProviderAdminController {

    private final ProviderAdminApi providers;

    public ProviderAdminController(ProviderAdminApi providers) {
        this.providers = providers;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return providers.list();
    }

    @GetMapping("/{name}/users")
    public List<Map<String, Object>> users(@PathVariable String name) {
        return providers.users(name);
    }

    @PutMapping("/{name}")
    public Map<String, Object> put(@PathVariable String name, @RequestBody(required = false) Map<String, Object> body,
                                   @RequestParam(value = "forgetAll", required = false) Boolean forgetAll) {
        return providers.put(name, body, Boolean.TRUE.equals(forgetAll));
    }

    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name,
                                       @RequestParam(value = "forgetAll", required = false) Boolean forgetAll) {
        providers.delete(name, Boolean.TRUE.equals(forgetAll));
        return Responses.noContent();
    }

    @DeleteMapping("/{name}/shared")
    public ResponseEntity<Void> disconnectShared(@PathVariable String name) {
        providers.disconnectShared(name);
        return Responses.noContent();
    }

    @DeleteMapping("/{name}/users/{id}")
    public ResponseEntity<Void> revoke(@PathVariable String name, @PathVariable String id) {
        providers.revoke(name, id);
        return Responses.noContent();
    }
}
