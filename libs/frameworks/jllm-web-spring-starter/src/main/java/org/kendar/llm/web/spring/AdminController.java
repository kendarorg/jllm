package org.kendar.llm.web.spring;

import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.admin.AdminApi;
import org.kendar.llm.web.commons.admin.ToolCatalogView;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** {@code /api/admin/**}: binds the request, calls the {@link AdminApi}. The admin gate has already run. */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final AdminApi admin;

    public AdminController(AdminApi admin) {
        this.admin = admin;
    }

    @GetMapping("/users")
    public List<Map<String, Object>> userList() {
        return admin.userList();
    }

    @PostMapping("/users")
    public ResponseEntity<Map<String, Object>> createUser(@RequestBody(required = false) Map<String, Object> body) {
        return Responses.entity(admin.createUser(body));
    }

    @PutMapping("/users/{id}")
    public Map<String, Object> updateUser(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return admin.updateUser(id, body);
    }

    @PutMapping("/users/{id}/limits")
    public Map<String, Object> setLimits(@PathVariable String id,
                                         @RequestBody(required = false) com.fasterxml.jackson.databind.JsonNode body) {
        return admin.setLimits(id, body);
    }

    @PostMapping("/users/{id}/password")
    public Map<String, Object> setPassword(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return admin.setPassword(id, body);
    }

    @PostMapping("/users/{id}/unlock")
    public Map<String, Object> unlockUser(@PathVariable String id) {
        return admin.unlockUser(id);
    }

    /** The user's data as a zip, for a data-subject request or before the delete. */
    @GetMapping("/users/{id}/export")
    public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> exportUser(
            @PathVariable String id) {
        return Responses.download(admin.exportUser(id));
    }

    @DeleteMapping("/users/{id}")
    public ResponseEntity<Void> deleteUser(@PathVariable String id,
                                           @RequestAttribute(value = Principal.ATTR, required = false) Principal me) {
        admin.deleteUser(id, me);
        return Responses.noContent();
    }

    @GetMapping("/sandbox/installation")
    public Map<String, Object> installation() {
        return admin.installation();
    }

    @PutMapping("/sandbox/installation")
    public Map<String, Object> putInstallation(@RequestBody(required = false) Map<String, Object> body) {
        return admin.putInstallation(body);
    }

    @GetMapping("/sandbox/docker-hosts")
    public Map<String, Object> dockerHosts() {
        return admin.dockerHosts();
    }

    @PutMapping("/sandbox/docker-hosts")
    public Map<String, Object> putDockerHosts(@RequestBody(required = false) Map<String, Object> body) {
        return admin.putDockerHosts(body);
    }

    /** The docker host is gone: its users' containers start again on other hosts from their newest snapshots. */
    @PostMapping("/sandbox/docker-hosts/{name}/lost")
    public Map<String, Object> markDockerHostLost(@PathVariable String name) {
        return admin.markDockerHostLost(name);
    }

    @DeleteMapping("/sandbox/docker-hosts/{name}/lost")
    public Map<String, Object> clearDockerHostLost(@PathVariable String name) {
        return admin.clearDockerHostLost(name);
    }

    @GetMapping("/sandbox/images")
    public Map<String, Object> sandboxImages() {
        return admin.sandboxImages();
    }

    @PutMapping("/sandbox/images")
    public Map<String, Object> putSandboxImages(@RequestBody(required = false) Map<String, Object> body) {
        return admin.putSandboxImages(body);
    }

    @PutMapping("/users/{id}/docker-host")
    public Map<String, Object> setUserDockerHost(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return admin.setUserDockerHost(id, body);
    }

    @GetMapping("/roles")
    public List<Map<String, Object>> roleList() {
        return admin.roleList();
    }

    @PostMapping("/roles")
    public ResponseEntity<Map<String, Object>> createRole(@RequestBody(required = false) Map<String, Object> body) {
        return Responses.entity(admin.createRole(body));
    }

    @PutMapping("/roles/{name}")
    public Map<String, Object> updateRole(@PathVariable String name, @RequestBody(required = false) Map<String, Object> body) {
        return admin.updateRole(name, body);
    }

    @DeleteMapping("/roles/{name}")
    public ResponseEntity<Void> deleteRole(@PathVariable String name) {
        admin.deleteRole(name);
        return Responses.noContent();
    }

    @GetMapping("/roles/{name}/settings")
    public Map<String, Object> roleSettings(@PathVariable String name) {
        return admin.roleSettings(name);
    }

    @PutMapping("/roles/{name}/settings/{feature}")
    public Map<String, Object> putRoleSetting(@PathVariable String name, @PathVariable String feature,
                                              @RequestBody(required = false) Object body) {
        return admin.putRoleSetting(name, feature, body);
    }

    @DeleteMapping("/roles/{name}/settings/{feature}")
    public Map<String, Object> deleteRoleSetting(@PathVariable String name, @PathVariable String feature) {
        return admin.deleteRoleSetting(name, feature);
    }

    @GetMapping("/auth/role-mapping")
    public Map<String, Object> roleMapping() {
        return admin.roleMapping();
    }

    @PutMapping("/auth/role-mapping")
    public Map<String, Object> putRoleMapping(@RequestBody(required = false) Map<String, Object> body) {
        return admin.putRoleMapping(body);
    }

    @DeleteMapping("/auth/role-mapping")
    public Map<String, Object> resetRoleMapping() {
        return admin.resetRoleMapping();
    }

    @PostMapping("/auth/role-mapping/preview")
    public Map<String, Object> previewRoleMapping(@RequestBody(required = false) Map<String, Object> body) {
        return admin.previewRoleMapping(body);
    }

    @GetMapping("/catalog")
    public ToolCatalogView.Catalog catalog() {
        return admin.catalog();
    }

    @GetMapping("/skills")
    public List<Map<String, Object>> skillList() {
        return admin.skillList();
    }

    @GetMapping("/skills/{name}")
    public Map<String, Object> skill(@PathVariable String name) {
        return admin.skill(name);
    }

    @PostMapping("/skills")
    public ResponseEntity<Map<String, Object>> createSkill(@RequestBody(required = false) Map<String, Object> body) {
        return Responses.entity(admin.createSkill(body));
    }

    @PutMapping("/skills/{name}")
    public Map<String, Object> updateSkill(@PathVariable String name, @RequestBody(required = false) Map<String, Object> body) {
        return admin.updateSkill(name, body);
    }

    @DeleteMapping("/skills/{name}")
    public ResponseEntity<Void> deleteSkill(@PathVariable String name) {
        admin.deleteSkill(name);
        return Responses.noContent();
    }
}
