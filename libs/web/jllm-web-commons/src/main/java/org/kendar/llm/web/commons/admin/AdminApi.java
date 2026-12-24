package org.kendar.llm.web.commons.admin;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.skills.SkillCatalog;
import org.kendar.llm.web.commons.Api;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.Reply;
import org.kendar.llm.web.commons.auth.AuthApi;
import org.kendar.llm.web.commons.auth.IdpSetting;
import org.kendar.llm.web.commons.auth.LoginThrottle;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.kendar.llm.web.commons.auth.RoleMapper;
import org.kendar.llm.web.commons.auth.RoleMappingOptions;
import org.kendar.llm.web.commons.auth.RoleMappingSettings;
import org.kendar.llm.harness.identity.LoginSessionRepository;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.me.MeApi;
import org.kendar.llm.web.commons.users.Permissions;
import org.kendar.llm.web.commons.users.SandboxBackend;
import org.kendar.llm.web.commons.users.ScopeMigration;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleSandbox;
import org.kendar.llm.harness.identity.UserLifecycle;
import org.kendar.llm.harness.identity.RoleInUseException;
import org.kendar.llm.harness.identity.UnknownRoleException;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.llm.LiteLlmLimits;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Administration of users, roles and global skills, plus the catalog of everything a role can be granted. Only
 * admins get here ({@link org.kendar.llm.web.commons.Gate#decideAdmin}). The {@code admin} role is fixed; at least one admin user remains; an
 * admin cannot delete their own account.
 */
public class AdminApi {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AdminApi.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>> OBJECT =
            new com.fasterxml.jackson.core.type.TypeReference<>() {
            };

    private final UserRepository users;
    private final Permissions permissions;
    private final SkillRepository skills;
    private final LoginSessionRepository sessions;
    private final AgentHarness harness;
    private final ToolCatalogView catalog;
    private final RoleMappingSettings roleMapping;
    private final LoginThrottle throttle;
    private final DockerHostSettings dockerHosts;
    private final ImageSettings images;
    private final InstallationSettings installation;
    private final UserLifecycle lifecycle;
    private final ScopeMigration migration;
    private final LiteLlmKeys liteLlm;
    private final SandboxBackend sandbox;

    /**
     * @param roleMapping the options of the identity provider role mapping
     * @param throttle    the sign-in throttle, whose locks an administrator can lift
     * @param dockerHosts  the allowlist of docker hosts for the sandbox containers
     * @param images       the container images roles may use
     * @param installation this deployment's id (mixed into sandbox container/volume names)
     * @param lifecycle    the clean-up steps run when a user is deleted
     * @param sandbox      the container runner, for the workspace migration of a scope change
     * @param liteLlm      the LiteLLM keys of the users ({@link LiteLlmKeys#disabled()} when not configured)
     */
    public AdminApi(UserRepository users, Permissions permissions, SkillRepository skills, LoginSessionRepository sessions,
                    AgentHarness harness, ToolCatalogView catalog, RoleMappingSettings roleMapping,
                    LoginThrottle throttle, DockerHostSettings dockerHosts, ImageSettings images,
                    InstallationSettings installation, UserLifecycle lifecycle, SandboxBackend sandbox,
                    LiteLlmKeys liteLlm) {
        this.liteLlm = liteLlm;
        UserDataSteps.register(lifecycle, harness, users, skills, permissions, sessions, throttle);
        this.migration = new ScopeMigration(users, harness, sandbox);
        this.sandbox = sandbox;
        this.throttle = throttle;
        this.images = images;
        this.installation = installation;
        this.lifecycle = lifecycle;
        this.dockerHosts = dockerHosts;
        this.users = users;
        this.permissions = permissions;
        this.skills = skills;
        this.sessions = sessions;
        this.harness = harness;
        this.catalog = catalog;
        this.roleMapping = roleMapping;
    }

    /** Logs and raises an audit event for the current administrator ({@link AdminAudit}). */
    private void audit(String action, String target, String detail) {
        AdminAudit.emit(harness, AdminAudit.actor(), action, target, detail);
    }

    // ---- users

    /**
     * {@code roleManagedByIdp}: the role mapping is enabled and the user is linked to the identity provider, so the next
     * sign-in through the provider sets the role from the groups (overwriting one set here), password or not.
     */
    private Map<String, Object> row(User u) {
        Map<String, Object> m = new LinkedHashMap<>(AuthApi.visible(u));
        m.put("roleManagedByIdp", u.external() && roleMapping.current().enabled());
        m.put("ownSkills", skills.own(u.id()).size());
        m.put("disabledTools", u.disabledTools());
        m.put("disabledSkills", u.disabledSkills());
        m.put("limits", u.limits().toJson()); // only the keys that override the global limits
        m.put("flowTools", u.flowTools().toJson()); // what the user switched off per flow (read only here)
        m.put("dockerHost", DockerHostSettings.overrideOf(u)); // allowlist name, null = the main host
        m.put("expiresAt", u.expiresAt() == null ? null : u.expiresAt().toString()); // ISO instant; null = never
        m.put("lockedFor", throttle.lockedForUser(u.id())); // seconds; 0 = not locked
        return m;
    }

    /** Whether another user than {@code except} has this email (ignoring case); the sign-in links by it. */
    private boolean emailTaken(String email, String except) {
        return users.findByEmail(email).stream().anyMatch(u -> !u.id().equals(except));
    }

    private long admins() {
        return users.all().stream().filter(User::admin).count();
    }

    public List<Map<String, Object>> userList() {
        return users.all().stream().map(this::row).toList();
    }

    /**
     * Creates a user. With a {@code password} it is the user's password; without one a random one-time password is
     * generated, returned once as {@code temporaryPassword}, and the user must change it at the first sign-in.
     */
    public Reply<Map<String, Object>> createUser(Map<String, Object> body) {
        String id = Api.text(body, "id");
        String role = Api.text(body, "role");
        String password = Api.text(body, "password");
        String email = Api.text(body, "email");
        if (!UserRepository.validId(id)) throw new ApiException(400, "Login: 1-64 of a-z, 0-9, '_' and '-'");
        if (permissions.role(role).isEmpty()) throw new ApiException(400, "Unknown role " + role);
        if (users.exists(id)) throw new ApiException(409, "User " + id + " exists");
        if (emailTaken(email, null)) throw new ApiException(409, "Email " + email + " belongs to another user");
        String hash;
        String generated = null;
        if (password != null && !password.isEmpty()) {
            String invalid = MeApi.invalidPassword(id, password);
            if (invalid != null) throw new ApiException(400, invalid);
            hash = PasswordHasher.hash(password);
        } else {
            generated = PasswordHasher.generate();
            hash = PasswordHasher.hashTemporary(generated);
        }
        try {
            User created = users.create(id, Api.text(body, "name"), role, hash, email);
            liteLlm.signedIn(created);
            Map<String, Object> out = row(created);
            if (generated != null) out.put("temporaryPassword", generated);
            return Reply.status(201, out);
        } catch (UnknownRoleException e) {
            throw new ApiException(400, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ApiException(409, e.getMessage());
        }
    }

    public Map<String, Object> updateUser(String id, Map<String, Object> body) {
        Optional<User> found = users.find(id);
        if (found.isEmpty()) throw new ApiException(404, "Unknown user " + id);
        String name = Api.text(body, "name");
        String role = Api.text(body, "role");
        if (role != null) {
            if (permissions.role(role).isEmpty()) throw new ApiException(400, "Unknown role " + role);
            if (found.get().admin() && !User.ADMIN_ROLE.equals(role) && admins() <= 1) {
                throw new ApiException(409, "The last admin cannot lose the admin role");
            }
        }
        User updated = found.get();
        if (body != null && body.containsKey("email")) {
            String email = Api.text(body, "email");
            if (emailTaken(email, id)) throw new ApiException(409, "Email " + email + " belongs to another user");
            updated = users.setEmail(id, email);
        }
        if (name != null && !name.isBlank()) updated = users.setName(id, name);
        if (body != null && body.containsKey("expiresAt")) {
            updated = users.setExpiry(id, parseExpiry(body.get("expiresAt")));
            audit("user.expiry", id, String.valueOf(updated.expiresAt()));
        }
        if (role != null) {
            try {
                String before = updated.role();
                updated = users.setRole(id, role);
                audit("user.role", id, before + " -> " + role);
                liteLlm.roleChanged(updated);
            } catch (UnknownRoleException e) {
                throw new ApiException(400, e.getMessage());
            }
        }
        return row(updated);
    }

    /** An ISO-8601 instant (or epoch milliseconds); null or blank clears the expiry (never). 400 when invalid. */
    private static java.time.Instant parseExpiry(Object v) {
        if (v == null || v.toString().isBlank()) return null;
        try {
            return v instanceof Number n ? java.time.Instant.ofEpochMilli(n.longValue())
                    : java.time.Instant.parse(v.toString().strip());
        } catch (java.time.DateTimeException e) {
            throw new ApiException(400, "expiresAt must be an ISO-8601 instant such as 2027-01-31T12:00:00Z, or empty");
        }
    }

    /**
     * {@code PUT /api/admin/users/{id}/limits}: sets the user's override of the run limits
     * ({@code subAgentTimeoutSeconds}, {@code subAgentBatchTimeoutSeconds} 1..86400, {@code turnExtensionEnabled},
     * {@code maxExtensions} 1..100, {@code maxTurnsPerExtension} 1..1000). An absent key is kept, {@code null} removes it
     * (the global value applies). Administrators only (the admin gate); the user's own endpoints never write it. Takes
     * effect from the user's next run.
     */
    public Map<String, Object> setLimits(String id, JsonNode body) {
        Optional<User> found = users.find(id);
        if (found.isEmpty()) throw new ApiException(404, "Unknown user " + id);
        if (body == null || !body.isObject()) throw new ApiException(400, "The limits must be a JSON object");
        com.fasterxml.jackson.databind.node.ObjectNode merged = found.get().limits().toJson();
        body.fields().forEachRemaining(e -> {
            if (e.getValue().isNull()) merged.remove(e.getKey());
            else merged.set(e.getKey(), e.getValue());
        });
        org.kendar.llm.harness.auth.UserLimits limits;
        try {
            limits = org.kendar.llm.harness.auth.UserLimits.fromJson(merged);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        audit("user.limits", id, limits.toJson().toString());
        return row(users.setLimits(id, limits));
    }

    /**
     * Sets a new password, or generates a one-time one when none is given (returned once as
     * {@code temporaryPassword}; the user must change it at the first sign-in). Signs the user out everywhere.
     */
    public Map<String, Object> setPassword(String id, Map<String, Object> body) {
        Optional<User> target = users.find(id);
        if (target.isEmpty()) throw new ApiException(404, "Unknown user " + id);
        if (target.get().passwordless()) {
            throw new ApiException(409, "This account signs in through the identity provider");
        }
        String password = Api.text(body, "password");
        Map<String, Object> out = new LinkedHashMap<>();
        String hash;
        if (password != null && !password.isEmpty()) {
            String invalid = MeApi.invalidPassword(id, password);
            if (invalid != null) throw new ApiException(400, invalid);
            hash = PasswordHasher.hash(password);
        } else {
            String generated = PasswordHasher.generate();
            hash = PasswordHasher.hashTemporary(generated);
            out.put("temporaryPassword", generated);
        }
        users.setPassword(id, hash);
        sessions.revokeUser(id, null);
        throttle.resetUser(id);
        return out;
    }

    /** {@code POST /api/admin/users/{id}/unlock}: lifts the sign-in lock of a login (the 30 minutes after 3 failures). */
    public Map<String, Object> unlockUser(String id) {
        if (users.find(id).isEmpty()) throw new ApiException(404, "Unknown user " + id);
        boolean wasLocked = throttle.lockedForUser(id) > 0;
        throttle.resetUser(id);
        return Map.of("id", id, "wasLocked", wasLocked);
    }

    public void deleteUser(String id,
                                             Principal me) {
        Optional<User> found = users.find(id);
        if (found.isEmpty()) throw new ApiException(404, "Unknown user " + id);
        if (me != null && me.id().equals(id)) throw new ApiException(409, "You cannot delete your own account");
        if (found.get().admin() && admins() <= 1) throw new ApiException(409, "The last admin cannot be deleted");
        remove(id, "user.delete");
        audit("user.delete", id, "user and all their data removed");
    }

    /**
     * The expiry sweep: removes every user whose expiry is not after {@code now}, through the same path as the admin
     * delete ({@link #remove}: containers, volumes, snapshots and backup records first). A user without expiry is never
     * touched; the last admin and a user whose clean-up fails are kept and retried at the next sweep.
     *
     * @return the ids removed
     */
    public List<String> expireUsers(java.time.Instant now) {
        List<String> removed = new java.util.ArrayList<>();
        for (User u : users.all()) {
            if (!u.expired(now)) continue;
            if (u.admin() && admins() <= 1) {
                log.warn("User {} expired but is the last admin: kept", u.id());
                continue;
            }
            try {
                log.info("User {} expired at {}: removing", u.id(), u.expiresAt());
                remove(u.id(), "user.expire");
                audit("user.expire", u.id(), "expired at " + u.expiresAt() + ", user and all their data removed");
                removed.add(u.id());
            } catch (ApiException e) { // clean-up failed: kept, the next sweep retries
                log.warn("Expired user {} not removed: {}", u.id(), e.getMessage());
            }
        }
        return removed;
    }

    /**
     * Drops the user's data then deletes them; shared by the admin delete and the expiry sweep. The steps (sessions and
     * runs, then chats, files, skills, plugin storage, tokens, sandbox on every host, spend, ...; the user row last)
     * are the {@link UserLifecycle}'s; the outcome of each is raised as an AUDIT event. The user is kept when one fails,
     * so the admin can retry (the steps are idempotent).
     */
    private void remove(String id, String action) {
        var dropped = lifecycle.drop(id);
        audit(action + ".data", id, dropped.summary());
        if (!dropped.complete()) {
            log.warn("Deleting user {}: clean-up steps failed: {}", id, dropped.summary());
            throw new ApiException(500, "The user was not deleted, these clean-up steps failed (retry): " + dropped.summary());
        }
    }

    /**
     * {@code GET /api/admin/users/{id}/export}: a zip of the user's data, one folder per section (profile and settings,
     * chats with history, uploaded files and workspaces, skills, instructions, plugin storage, connections, spend, sandbox
     * records), for a data-subject request or before the delete. Audit records and settings backups are not in it.
     */
    public org.kendar.llm.web.commons.ByteStream exportUser(String id) {
        users.find(id).orElseThrow(() -> new ApiException(404, "Unknown user " + id));
        audit("user.export", id, "sections: " + String.join(", ", lifecycle.sections()));
        return new org.kendar.llm.web.commons.ByteStream("application/zip", null, "user-" + id + ".zip", out -> {
            var r = lifecycle.export(id, out);
            if (!r.complete()) log.warn("Export of user {}: sections failed: {}", id, r.failed());
        });
    }

    // ---- installation id

    /**
     * {@code GET /api/admin/sandbox/installation}: this deployment's id, mixed into sandbox container/volume names
     * and labels so two installations never collide when they share a Docker host.
     */
    public Map<String, Object> installation() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", installation.current());
        out.put("editable", installation.editable());
        return out;
    }

    /**
     * {@code PUT /api/admin/sandbox/installation}: sets this deployment's id (400 when invalid). Changing it is a
     * breaking rename: every sandbox container and volume name made from now on differs from before.
     */
    public Map<String, Object> putInstallation(Map<String, Object> body) {
        if (!installation.editable()) throw new ApiException(409, "The installation id is read-only here");
        Object id = body == null ? null : body.get("id");
        try {
            installation.put(id == null ? null : String.valueOf(id));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        audit("installation.update", "installation", installation.current());
        return installation();
    }

    // ---- docker hosts

    /** {@code GET /api/admin/sandbox/docker-hosts}: the allowlist, the main host and the users' overrides. */
    public Map<String, Object> dockerHosts() {
        Map<String, Object> out = MAPPER.convertValue(dockerHosts.current().toJson(), OBJECT);
        out.put("editable", dockerHosts.editable());
        out.put("inUse", DockerHostSettings.inUse(users.all()));
        return out;
    }

    /**
     * {@code PUT /api/admin/sandbox/docker-hosts}: replaces the allowlist (400 when invalid or an entry in use is
     * dropped). An entry newly marked {@code lost} is recovered as by {@link #markDockerHostLost}; one whose mark is
     * cleared must answer and be empty first (409).
     */
    public Map<String, Object> putDockerHosts(Map<String, Object> body) {
        if (!dockerHosts.editable()) throw new ApiException(409, "The docker hosts are read-only here");
        DockerHostSettings.Config before = dockerHosts.current();
        DockerHostSettings.Config next;
        try {
            next = DockerHostSettings.parse(MAPPER.valueToTree(body == null ? Map.of() : body));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        for (DockerHostSettings.Entry e : next.hosts()) {
            boolean was = before.hosts().stream().anyMatch(b -> b.name().equals(e.name()) && b.lost());
            if (was && !e.lost()) requireEmpty(e.name(), e.host());
        }
        try {
            dockerHosts.put(MAPPER.valueToTree(body == null ? Map.of() : body), DockerHostSettings.inUse(users.all()));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        audit("docker-hosts.update", "docker-hosts", String.valueOf(dockerHosts.current().toJson()));
        for (DockerHostSettings.Entry e : next.hosts()) {
            boolean was = before.hosts().stream().anyMatch(b -> b.name().equals(e.name()) && b.lost());
            if (e.lost() && !was) recover(e.name(), e.host());
        }
        return dockerHosts();
    }

    /**
     * {@code POST /api/admin/sandbox/docker-hosts/{name}/lost}: the host is gone. It is marked lost (nobody is placed
     * on it, an override naming it is ignored), its containers are forgotten on every node, and each owner's next
     * container starts on another host from its newest snapshot. Returns {@code recovered}: the owners moved, with
     * the snapshot each starts from (null: none, it starts empty).
     */
    public Map<String, Object> markDockerHostLost(String name) {
        if (!dockerHosts.editable()) throw new ApiException(409, "The docker hosts are read-only here");
        org.kendar.llm.harness.sandbox.DockerHostSpec spec;
        try {
            spec = dockerHosts.markLost(name, true);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        Map<String, Object> out = dockerHosts();
        out.put("recovered", recover(name, spec.host()));
        return out;
    }

    /**
     * {@code DELETE /api/admin/sandbox/docker-hosts/{name}/lost}: the host may be used again; only once it answers
     * and holds no sandbox container nor volume (409 otherwise: the sweep empties a lost host when it answers).
     */
    public Map<String, Object> clearDockerHostLost(String name) {
        if (!dockerHosts.editable()) throw new ApiException(409, "The docker hosts are read-only here");
        var spec = dockerHosts.spec(name).orElseThrow(() -> new ApiException(404, "Unknown docker host '" + name + "'"));
        if (!dockerHosts.lost(name)) return dockerHosts();
        requireEmpty(name, spec.host());
        try {
            dockerHosts.markLost(name, false);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        audit("docker-host.restored", name, spec.host());
        return dockerHosts();
    }

    private void requireEmpty(String name, String host) {
        if (!sandbox.hostEmpty(host)) {
            throw new ApiException(409, "Docker host '" + name + "' is lost and not empty yet (or does not answer): the "
                    + "sweep removes the sandbox containers and volumes left on it once it answers; try again after it");
        }
    }

    private List<Map<String, Object>> recover(String name, String host) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var r : sandbox.recoverHost(host)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("owner", r.ownerKey());
            m.put("container", r.container());
            m.put("snapshot", r.snapshot());
            out.add(m);
        }
        long without = out.stream().filter(m -> m.get("snapshot") == null).count();
        audit("docker-host.lost", name, host + ": " + out.size() + " owner(s) moved to other hosts"
                + (without > 0 ? ", " + without + " without a snapshot (they start empty)" : ""));
        return out;
    }

    /** {@code PUT /api/admin/users/{id}/docker-host}: {@code {dockerHost: name}} sets the override, null or blank clears it. */
    public Map<String, Object> setUserDockerHost(String id, Map<String, Object> body) {
        User u = users.find(id).orElseThrow(() -> new ApiException(404, "Unknown user " + id));
        Object raw = body == null ? null : body.get("dockerHost");
        if (raw != null && !(raw instanceof String)) throw new ApiException(400, "'dockerHost' must be the name of an allowed docker host");
        String name = raw == null || ((String) raw).isBlank() ? null : ((String) raw).strip();
        if (name != null && dockerHosts.spec(name).isEmpty()) {
            throw new ApiException(400, "Unknown docker host '" + name + "': only the hosts of the allowlist can be named");
        }
        try {
            User saved = users.setSettings(id, DockerHostSettings.withOverride(u.settings(), name));
            audit("user.docker-host", id, String.valueOf(name));
            return row(saved);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    // ---- allowed images

    /** {@code GET /api/admin/sandbox/images}: the allowed images with their mode, whether they are pinned and the roles using them. */
    public Map<String, Object> sandboxImages() {
        return MAPPER.convertValue(images.view(permissions.roles()), OBJECT);
    }

    /** {@code PUT /api/admin/sandbox/images}: replaces the list (400 when invalid or an image a role uses is dropped or re-moded). */
    public Map<String, Object> putSandboxImages(Map<String, Object> body) {
        if (!images.editable()) throw new ApiException(409, "The allowed images are read-only here");
        try {
            images.put(MAPPER.valueToTree(body == null ? Map.of() : body), ImageSettings.inUse(permissions.roles()));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        audit("images.update", "sandbox-images", String.valueOf(MAPPER.valueToTree(body == null ? Map.of() : body)));
        return sandboxImages();
    }

    // ---- roles

    private Map<String, Object> row(Role r, List<User> all) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", r.name());
        m.put("tools", r.tools());
        m.put("readOnly", r.readOnly());
        m.put("approval", r.approval());
        m.put("unattended", r.unattended());
        Map<String, String> perms = new LinkedHashMap<>();
        r.toolPermissions().forEach((pattern, p) -> perms.put(pattern, p.name().toLowerCase()));
        m.put("toolPermissions", perms);
        Map<String, Object> sb = new LinkedHashMap<>();
        sb.put("kind", r.sandbox().kind().wire());
        sb.put("scope", r.sandbox().scope());
        sb.put("scopes", r.sandbox().scopes());
        sb.put("downloadBackups", r.sandbox().downloadBackups());
        sb.put("network", r.sandbox().network());
        sb.put("localFallback", r.sandbox().localFallback());
        sb.put("images", r.sandbox().images());
        sb.put("defaultImage", r.sandbox().defaultImage());
        JsonNode stored = r.sandbox().toJson();
        sb.put("limits", MAPPER.convertValue(stored.path("limits").isMissingNode() ? null : stored.path("limits"), Object.class));
        sb.put("cleanup", MAPPER.convertValue(stored.path("cleanup").isMissingNode() ? null : stored.path("cleanup"), Object.class));
        m.put("sandbox", sb);
        m.put("settings", settingsView(r));
        m.put("fixed", r.fixed());
        m.put("users", all.stream().filter(u -> r.name().equals(u.role())).count());
        return m;
    }

    public List<Map<String, Object>> roleList() {
        List<User> all = users.all();
        return permissions.roles().stream().map(r -> row(r, all)).toList();
    }

    public Reply<Map<String, Object>> createRole(Map<String, Object> body) {
        String name = Api.text(body, "name");
        if (User.ADMIN_ROLE.equals(name)) throw new ApiException(409, "The admin role is fixed");
        if (!Permissions.validName(name)) throw new ApiException(400, "Role: 1-64 of a-z, 0-9, '_' and '-'");
        if (permissions.role(name).isPresent()) throw new ApiException(409, "Role " + name + " exists");
        return Reply.status(201, saveRole(name, body));
    }

    public Map<String, Object> updateRole(String name, Map<String, Object> body) {
        if (User.ADMIN_ROLE.equals(name)) { // every tool stays; only the approval changes
            try {
                return saveWithMigration(Role.admin(Api.text(body, "approval"), toolPermissions(body),
                        settings(body, permissions.role(name).map(Role::settings).orElse(Map.of()))), confirmed(body));
            } catch (IllegalArgumentException e) {
                throw new ApiException(400, e.getMessage());
            }
        }
        if (permissions.role(name).isEmpty()) throw new ApiException(404, "Unknown role " + name);
        return saveRole(name, body);
    }

    private Map<String, Object> saveRole(String name, Map<String, Object> body) {
        List<String> tools = strings(body, "tools");
        if (tools == null) throw new ApiException(400, "'tools' must be an array of strings");
        if (tools.stream().anyMatch(t -> t.isBlank() || t.length() > 200)) {
            throw new ApiException(400, "Invalid tool entry");
        }
        boolean readOnly = body != null && Boolean.TRUE.equals(body.get("readOnly"));
        String approval = Api.text(body, "approval");
        try {
            Object un = body == null ? null : body.get("unattended");
            if (un != null && !(un instanceof Boolean)) throw new ApiException(400, "'unattended' must be true or false");
            boolean unattended = un == null ? permissions.role(name).map(Role::unattended).orElse(false) : (Boolean) un;
            Role candidate = new Role(name, tools.stream().distinct().toList(),
                    readOnly, approval, unattended, toolPermissions(body),
                    settings(body, permissions.role(name).map(Role::settings).orElse(Map.of())));
            return saveWithMigration(candidate, confirmed(body));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    /** Whether the sandbox of the body carries {@code confirmMigration: true}: the admin saw the scope-change warning. */
    private static boolean confirmed(Map<String, Object> body) {
        Object sb = body == null ? null : body.get("sandbox");
        return sb instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("confirmMigration"));
    }

    /**
     * Saves the role. When its scope change moves the container scope of users (per chat to per user or the reverse) the
     * save is refused with 409 until the admin confirms ({@code sandbox.confirmMigration: true}); the warning says that
     * containers are dropped and only the workspace is kept. After the save the workspaces are moved; the answer carries
     * {@code migration}: {@code {userId: {migrated, failed, overQuota}}}.
     */
    private Map<String, Object> saveWithMigration(Role candidate, boolean confirm) {
        List<ScopeMigration.Change> changes = migration.changes(permissions.role(candidate.name()).orElse(null), candidate);
        if (!changes.isEmpty() && !confirm) {
            throw new ApiException(409, "Changing the scope drops the containers of " + changes.size() + " user(s) and keeps "
                    + "only their workspace (the files); installed packages and other container state are lost. Running "
                    + "commands are stopped. Send sandbox.confirmMigration=true to apply.");
        }
        Role saved = permissions.save(candidate);
        audit("role.save", saved.name(), "tools=" + saved.tools() + " readOnly=" + saved.readOnly() + " approval="
                + saved.approval() + " toolPermissions=" + saved.toolPermissions() + " sandbox=" + saved.sandbox().toJson()
                + (changes.isEmpty() ? "" : " scope change for " + changes.size() + " user(s)"));
        liteLlm.roleSaved(saved.name());
        Map<String, Object> out = row(saved, users.all());
        if (!changes.isEmpty()) out.put("migration", ScopeMigration.view(migration.run(changes)));
        return out;
    }

    /**
     * The settings of a saved role. {@code settings}: the whole map (object of feature to JSON), absent keeps
     * {@code current}; {@code sandbox}: {@code {kind: none|shared-local|docker-isolated|docker-open, scope, network, localFallback, limits: {memory, cpus, pidsLimit}, cleanup: {idleMinutes, action, retentionDays, maxWorkspaceBytes, maxImageBytes, keepImages}, images: [names of the allowed images], defaultImage}}, absent
     * keeps the sandbox of the map (a client that does not know a field must not take it away). Each known feature is
     * validated (400).
     */
    private Map<String, JsonNode> settings(Map<String, Object> body, Map<String, JsonNode> current) {
        Map<String, JsonNode> out = new LinkedHashMap<>(current);
        Object raw = body == null ? null : body.get("settings");
        if (raw != null) {
            if (!(raw instanceof Map<?, ?> m)) throw new IllegalArgumentException("'settings' must be an object of feature to JSON");
            out.clear();
            m.forEach((k, v) -> out.put(String.valueOf(k), MAPPER.valueToTree(v)));
        }
        Object sb = body == null ? null : body.get("sandbox");
        if (sb != null) {
            if (!(sb instanceof Map<?, ?>)) throw new IllegalArgumentException("'sandbox' must be an object {kind, scope, network, localFallback}");
            out.put(Role.SANDBOX, MAPPER.valueToTree(sb));
        }
        validate(out);
        return out;
    }

    /** Strict checks of the features this server knows; the stored form of the sandbox is its normalized one. */
    private void validate(Map<String, JsonNode> settings) {
        JsonNode sb = settings.get(Role.SANDBOX);
        if (sb != null && !sb.isNull()) {
            RoleSandbox parsed = RoleSandbox.parse(sb);
            images.check(parsed); // only images of the admin's list, with the mode the kind needs
            settings.put(Role.SANDBOX, parsed.toJson());
        }
        JsonNode modes = settings.get(Role.ALLOWED_MODES);
        if (modes != null && !modes.isNull()) settings.put(Role.ALLOWED_MODES, Role.modesJson(Role.modes(modes)));
        JsonNode ownKeys = settings.get(Role.OWN_PROVIDER_KEYS);
        if (ownKeys != null && !ownKeys.isNull() && !ownKeys.isBoolean()) {
            throw new IllegalArgumentException("'" + Role.OWN_PROVIDER_KEYS + "' must be true or false");
        }
        JsonNode runCommands = settings.get(Role.RUN_COMMANDS);
        if (runCommands != null && !runCommands.isNull() && !runCommands.isBoolean()) {
            throw new IllegalArgumentException("'" + Role.RUN_COMMANDS + "' must be true or false");
        }
        JsonNode budget = settings.get(Role.COST_BUDGET);
        if (budget != null && !budget.isNull()) {
            settings.put(Role.COST_BUDGET, org.kendar.llm.harness.identity.CostBudget.parse(budget).toJson());
        }
        JsonNode limits = settings.get(LiteLlmLimits.SETTING);
        if (limits != null && !limits.isNull()) LiteLlmLimits.parse(limits);
        JsonNode rate = settings.get(org.kendar.llm.web.commons.limits.RoleLimits.SETTING);
        if (rate != null && !rate.isNull()) {
            settings.put(org.kendar.llm.web.commons.limits.RoleLimits.SETTING,
                    org.kendar.llm.web.commons.limits.RoleLimits.parse(rate).toJson());
        }
        JsonNode idp = settings.get(IdpSetting.KEY);
        if (idp != null && !idp.isNull()) settings.put(IdpSetting.KEY, IdpSetting.parse(idp).toJson());
    }

    private static Map<String, Object> settingsView(Role r) {
        Map<String, Object> out = new LinkedHashMap<>();
        r.settings().forEach((k, v) -> out.put(k, MAPPER.convertValue(v, Object.class)));
        return out;
    }

    /** {@code GET /api/admin/roles/{name}/settings}: the settings map of a role. */
    public Map<String, Object> roleSettings(String name) {
        return settingsView(permissions.role(name).orElseThrow(() -> new ApiException(404, "Unknown role " + name)));
    }

    /** {@code PUT /api/admin/roles/{name}/settings/{feature}}: replaces one feature's settings. */
    public Map<String, Object> putRoleSetting(String name, String feature, Object value) {
        Role role = permissions.role(name).orElseThrow(() -> new ApiException(404, "Unknown role " + name));
        if (value == null) throw new ApiException(400, "A JSON value is required");
        try {
            Map<String, JsonNode> next = new LinkedHashMap<>(role.settings());
            next.put(feature, MAPPER.valueToTree(value));
            validate(next);
            Role candidate = new Role(role.name(), role.tools(), role.readOnly(), role.approval(),
                    role.unattended(), role.toolPermissions(), next);
            boolean confirm = Role.SANDBOX.equals(feature) && value instanceof Map<?, ?> m
                    && Boolean.TRUE.equals(m.get("confirmMigration"));
            Map<String, Object> saved = saveWithMigration(candidate, confirm);
            Map<String, Object> view = settingsView(permissions.role(name).orElseThrow());
            if (saved.containsKey("migration")) view.put("migration", saved.get("migration"));
            return view;
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
    }

    /** {@code DELETE /api/admin/roles/{name}/settings/{feature}}: removes one feature's settings. */
    public Map<String, Object> deleteRoleSetting(String name, String feature) {
        Role role = permissions.role(name).orElseThrow(() -> new ApiException(404, "Unknown role " + name));
        if (role.setting(feature) == null) throw new ApiException(404, "Role " + name + " has no settings '" + feature + "'");
        Role saved = permissions.save(role.withSetting(feature, null));
        audit("role.setting.delete", name, feature);
        liteLlm.roleSaved(name);
        return settingsView(saved);
    }

    private static String text(Object o) {
        return o == null ? null : o.toString();
    }

    /** {@code toolPermissions}: object of tool pattern to allow / ask / deny; absent = none. */
    private static Map<String, org.kendar.llm.harness.permission.ToolPermission> toolPermissions(
            Map<String, Object> body) {
        Object raw = body == null ? null : body.get("toolPermissions");
        Map<String, org.kendar.llm.harness.permission.ToolPermission> out = new LinkedHashMap<>();
        if (raw == null) return out;
        if (!(raw instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("'toolPermissions' must be an object of tool pattern to allow, ask or deny");
        }
        m.forEach((k, v) -> out.put(String.valueOf(k),
                org.kendar.llm.harness.permission.ToolPermission.parse(v == null ? null : v.toString())));
        return out;
    }

    public void deleteRole(String name) {
        if (User.ADMIN_ROLE.equals(name)) throw new ApiException(403, "The admin role is fixed");
        if (permissions.role(name).isEmpty()) throw new ApiException(404, "Unknown role " + name);
        // the same answer for every store: the file one cannot refuse by itself, the SQL one also has a foreign key
        List<String> holders = users.all().stream().filter(u -> name.equals(u.role())).map(User::id).toList();
        if (!holders.isEmpty()) throw new ApiException(409, new RoleInUseException(name, holders).getMessage());
        try {
            permissions.delete(name);
            audit("role.delete", name, "deleted");
            permissions.instructionRepository().deleteOwned(org.kendar.llm.harness.settings.InstructionRepository.Scope.ROLE, name);
        } catch (RoleInUseException e) { // a user got the role meanwhile
            throw new ApiException(409, e.getMessage());
        }
    }

    // ---- identity provider role mapping

    /**
     * {@code GET /api/admin/auth/role-mapping}: the options in force, whether they are stored (else the properties
     * apply), whether they can be edited, the default role and the values of the properties.
     */
    public Map<String, Object> roleMapping() {
        Map<String, Object> out = MAPPER.convertValue(roleMapping.current().toJson(), OBJECT);
        out.put("stored", roleMapping.stored());
        out.put("editable", roleMapping.editable());
        out.put("defaultRole", roleMapping.defaultRole());
        out.put("properties", MAPPER.convertValue(roleMapping.initial().toJson(), OBJECT));
        return out;
    }

    /** {@code PUT /api/admin/auth/role-mapping}: stores the options; an absent key keeps its value (400 on a bad one). */
    public Map<String, Object> putRoleMapping(Map<String, Object> body) {
        if (!roleMapping.editable()) throw new ApiException(409, "The role mapping options are read-only here");
        try {
            roleMapping.put(MAPPER.valueToTree(body == null ? Map.of() : body));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, e.getMessage());
        }
        return roleMapping();
    }

    /** {@code DELETE /api/admin/auth/role-mapping}: drops the stored options, so the properties apply again. */
    public Map<String, Object> resetRoleMapping() {
        if (!roleMapping.editable()) throw new ApiException(409, "The role mapping options are read-only here");
        roleMapping.reset();
        return roleMapping();
    }

    /**
     * {@code POST /api/admin/auth/role-mapping/preview}: the role a sign-in with {@code groups} (array of strings, or a
     * space or comma separated string) would get, and why. A dry run: it works whether the mapping is enabled or not.
     */
    public Map<String, Object> previewRoleMapping(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("groups");
        List<String> groups = new ArrayList<>();
        if (raw instanceof String s) {
            for (String g : s.split("[\\s,]+")) if (!g.isBlank()) groups.add(g.strip());
        } else if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof String s)) throw new ApiException(400, "'groups' must be strings");
                if (!s.isBlank()) groups.add(s.strip());
            }
        } else {
            throw new ApiException(400, "'groups' must be an array of strings or a string");
        }
        groups = groups.stream().distinct().toList();
        if (groups.size() > org.kendar.llm.web.commons.auth.OidcClient.MAX_GROUPS) {
            throw new ApiException(400, "At most " + org.kendar.llm.web.commons.auth.OidcClient.MAX_GROUPS + " groups");
        }
        RoleMappingOptions options = roleMapping.current();
        RoleMapper.Decision d = RoleMapper.decide(options, permissions.roles(), groups);
        return RoleMapper.view(options, roleMapping.defaultRole(), groups, d);
    }

    // ---- catalog

    public ToolCatalogView.Catalog catalog() {
        return catalog.all();
    }

    // ---- global skills

    public List<Map<String, Object>> skillList() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (SkillCatalog.Skill s : harness.skills().all()) {
            out.add(Map.of("name", s.name(), "description", s.description(), "source", "settings",
                    "shadows", List.of()));
        }
        for (SkillRepository.Skill s : skills.global()) {
            out.add(Map.of("name", s.name(), "description", s.description(), "source", "global",
                    "shadows", skills.ownersOf(s.name())));
        }
        return out;
    }

    public Map<String, Object> skill(String name) {
        Optional<SkillRepository.Skill> g = skills.findGlobal(name);
        if (g.isPresent()) {
            SkillRepository.Skill s = g.get();
            return Map.of("name", s.name(), "description", s.description(), "source", "global",
                    "content", s.content());
        }
        for (SkillCatalog.Skill s : harness.skills().all()) {
            if (!s.name().equals(name)) continue;
            try {
                return Map.of("name", s.name(), "description", s.description(),
                        "source", "settings", "content", s.text().read());
            } catch (java.io.IOException e) {
                throw new ApiException(404, "Skill file unreadable: " + name);
            }
        }
        throw new ApiException(404, "Unknown skill " + name);
    }

    private boolean settingsSkill(String name) {
        return harness.skills().all().stream().anyMatch(s -> s.name().equals(name));
    }

    public Reply<Map<String, Object>> createSkill(Map<String, Object> body) {
        String name = Api.text(body, "name");
        if (!SkillRepository.validName(name)) throw new ApiException(400, "Skill name: 1-64 of a-z, 0-9, '_' and '-'");
        if (settingsSkill(name) || skills.findGlobal(name).isPresent()) {
            throw new ApiException(409, "A skill named " + name + " exists");
        }
        return Reply.status(201, writeSkill(name, body));
    }

    public Map<String, Object> updateSkill(String name, Map<String, Object> body) {
        if (skills.findGlobal(name).isEmpty()) {
            throw settingsSkill(name) ? new ApiException(403, "Skills of the settings file are read-only")
                    : new ApiException(404, "Unknown skill " + name);
        }
        return writeSkill(name, body);
    }

    private Map<String, Object> writeSkill(String name, Map<String, Object> body) {
        try {
            SkillRepository.Skill s = skills.writeGlobal(name, Api.text(body, "description"), Api.text(body, "content"));
            return Map.of("name", s.name(), "description", s.description(),
                    "source", "global", "content", s.content(), "shadows", skills.ownersOf(name));
        } catch (SkillRepository.SkillTooLargeException e) {
            throw new ApiException(413, e.getMessage());
        }
    }

    public void deleteSkill(String name) {
        if (!skills.deleteGlobal(name)) {
            throw settingsSkill(name) ? new ApiException(403, "Skills of the settings file are read-only")
                    : new ApiException(404, "Unknown skill " + name);
        }
    }

    private static List<String> strings(Map<String, Object> body, String key) {
        if (body == null || !(body.get(key) instanceof List<?> list)) return null;
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof String s)) return null;
            out.add(s.strip());
        }
        return out.size() > 1000 ? null : out;
    }
}
