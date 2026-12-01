package org.kendar.llm.web.commons.me;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor;
import org.kendar.llm.harness.identity.LoginSessionRepository;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.skills.SkillCatalog;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.SimpleTool;
import org.kendar.llm.harness.tools.ToolKind;
import org.kendar.llm.web.commons.Api;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.Reply;
import org.kendar.llm.web.commons.admin.ToolCatalogView;
import org.kendar.llm.web.commons.auth.LoginThrottle;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.kendar.llm.web.commons.users.Permissions;
import org.kendar.llm.web.commons.users.SandboxBackend;
import org.kendar.llm.web.commons.users.ScopeMigration;
import org.kendar.llm.web.commons.ByteStream;
import org.kendar.llm.harness.identity.RoleSandbox;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The signed-in user's own settings: password, tools switched off, skills (own ones, and which of all skills are
 * on). Every change is for the whole user, all chats, from their next turn. No id in the paths: a user can only
 * reach their own account.
 */
public class MeApi {

    private final UserRepository users;
    private final Permissions permissions;
    private final SkillRepository skills;
    private final LoginSessionRepository sessions;
    private final LoginThrottle throttle;
    private final AgentHarness harness;
    private final ToolCatalogView catalog;
    private final SandboxBackend sandbox;
    private final ScopeMigration migration;

    public MeApi(UserRepository users, Permissions permissions, SkillRepository skills, LoginSessionRepository sessions,
                 LoginThrottle throttle, AgentHarness harness, ToolCatalogView catalog, SandboxBackend sandbox) {
        this.sandbox = sandbox;
        this.migration = new ScopeMigration(users, harness, sandbox);
        this.users = users;
        this.permissions = permissions;
        this.skills = skills;
        this.sessions = sessions;
        this.throttle = throttle;
        this.harness = harness;
        this.catalog = catalog;
    }

    /** The stored user behind the caller; 401 when there is none. */
    private User user(Principal principal) {
        return (principal == null ? Optional.<User>empty() : users.find(principal.id()))
                .orElseThrow(() -> new ApiException(401, "Sign in first"));
    }

    // ---- password

    /**
     * Changes the password and ends the user's other sessions.
     *
     * @param sessionToken the session of this request, which stays signed in; null for none
     */
    public void password(Map<String, Object> body, Principal principal, String sessionToken) {
        User u = user(principal);
        if (u.passwordless()) throw new ApiException(409, "This account signs in through the identity provider");
        String key = LoginThrottle.userKey(u.id(), null);
        long locked = throttle.begin(key);
        if (locked > 0) throw new ApiException(429, "Too many failed attempts; retry in " + locked + " s");
        String current = Api.text(body, "current");
        String next = Api.text(body, "next");
        if (!PasswordHasher.verify(u.id(), current, u.password())) {
            throttle.failure(key);
            throw new ApiException(401, "Current password is wrong");
        }
        throttle.success(key);
        String invalid = invalidPassword(u.id(), next);
        if (invalid != null) throw new ApiException(400, invalid);
        users.setPassword(u.id(), PasswordHasher.hash(next));
        sessions.revokeUser(u.id(), sessionToken);
    }

    /** Why a new password is refused; null when it is acceptable. */
    public static String invalidPassword(String id, String next) {
        if (next == null || next.length() < PasswordHasher.MIN_LENGTH) {
            return "The password needs at least " + PasswordHasher.MIN_LENGTH + " characters";
        }
        if (next.length() > 256) return "The password is too long";
        if (next.equals(PasswordHasher.defaultPassword(id))) return "The password cannot be the default one";
        return null;
    }

    // ---- sandbox

    /**
     * {@code GET /api/me/sandbox}: the sandbox of the user's role: {@code kind}, the {@code scope} in force, the
     * {@code scopes} they may pick from ({@code canChoose}: several; one is chosen automatically) and whether they may
     * download their workspace backups.
     */
    public Map<String, Object> sandbox(Principal principal) {
        User u = user(principal);
        RoleSandbox sb = permissions.sandboxOf(users, u.id());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", sb.kind().wire());
        out.put("scope", sb.kind().docker() ? (sb.scope() != null ? sb.scope() : sandbox.defaultScope()) : null);
        out.put("scopes", sb.allowedScopes());
        out.put("canChoose", sb.userChooses());
        out.put("downloadBackups", sb.downloadBackups());
        return out;
    }

    /**
     * {@code PUT /api/me/sandbox} {@code {scope, confirmMigration}}: the user picks one of the scopes their role allows.
     * Changing it drops their containers and keeps only the workspace: 409 until {@code confirmMigration} is true. The
     * answer is {@link #sandbox} plus {@code migration} when workspaces moved.
     */
    public Map<String, Object> setSandboxScope(Map<String, Object> body, Principal principal) {
        User u = user(principal);
        RoleSandbox role = permissions.role(u.role()).map(Role::sandbox).orElse(RoleSandbox.NONE);
        if (!role.userChooses()) throw new ApiException(409, "Your role has no scope to choose: "
                + (role.kind().docker() ? "it allows only one" : "it has no container sandbox"));
        String scope = Api.text(body, "scope");
        if (scope == null || !role.scopes().contains(scope)) {
            throw new ApiException(400, "'scope' must be one of " + role.scopes());
        }
        List<ScopeMigration.Change> changes = migration.change(u, role, scope);
        if (!changes.isEmpty() && !Boolean.TRUE.equals(body.get("confirmMigration"))) {
            throw new ApiException(409, "Changing the scope drops your containers and keeps only your workspace (the "
                    + "files); installed packages and other container state are lost. Running commands are stopped. "
                    + "Send confirmMigration=true to apply.");
        }
        users.setSettings(u.id(), Permissions.withScopeChoice(u.settings(), scope));
        org.kendar.llm.web.commons.admin.AdminAudit.emit(harness, u.id(), "user.sandbox-scope", u.id(),
                String.valueOf(scope) + (changes.isEmpty() ? "" : " (workspaces moved)"));
        Map<String, Object> out = new LinkedHashMap<>(sandbox(principal));
        if (!changes.isEmpty()) out.put("migration", ScopeMigration.view(migration.run(changes)));
        return out;
    }

    /**
     * The chat's container backup, to check the caller may have it: their role grants downloads, the chat is theirs
     * (anything else is 404, as if it did not exist) and the stored archive belongs to them.
     */
    private RemoteExecSandboxExecutor.BackupInfo ownBackup(String chatId, User u, String owner) {
        if (!permissions.sandboxOf(users, u.id()).downloadBackups()) {
            throw new ApiException(403, "Your role may not download workspace backups");
        }
        var chat = harness.sessions().find(chatId);
        if (chat.isEmpty() || !u.id().equals(chat.get().principal())) throw new ApiException(404, "Unknown chat");
        return sandbox.backupInfo(owner).filter(i -> u.id().equals(i.userId()))
                .orElseThrow(() -> new ApiException(404, "No backup of this workspace yet"));
    }

    /**
     * {@code GET /api/me/sandbox/backup?chat=<id>}: the workspace archive (zip) of the chat's container, streamed from
     * the backup storage. The container of a user-scope chat holds all the user's chats. Only the caller's own.
     */
    public ByteStream downloadBackup(String chatId, Principal principal) {
        User u = user(principal);
        String owner = chatOwner(chatId, u);
        var info = ownBackup(chatId, u, owner);
        return new ByteStream("application/zip", info.size(), "workspace-" + owner.replace('/', '-') + ".zip", out -> {
            try (java.io.InputStream in = sandbox.openBackup(owner)) {
                in.transferTo(out);
            }
        });
    }

    /** {@code POST /api/me/sandbox/backup} {@code {chat}}: backs the chat's container up now; answers the stored backup. */
    public Map<String, Object> backupNow(Map<String, Object> body, Principal principal) {
        User u = user(principal);
        String chatId = Api.text(body, "chat");
        String owner = chatOwner(chatId, u);
        if (!permissions.sandboxOf(users, u.id()).downloadBackups()) {
            throw new ApiException(403, "Your role may not download workspace backups");
        }
        String message = sandbox.backupNow(chatId);
        var info = ownBackup(chatId, u, owner);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("message", message);
        out.put("size", info.size());
        out.put("createdAt", info.createdAt());
        return out;
    }

    private String chatOwner(String chatId, User u) {
        if (chatId == null || chatId.isBlank()) throw new ApiException(400, "'chat' is required");
        var chat = harness.sessions().find(chatId);
        if (chat.isEmpty() || !u.id().equals(chat.get().principal())) throw new ApiException(404, "Unknown chat");
        String owner = sandbox.backupOwnerOf(chatId);
        if (owner == null) throw new ApiException(404, "No container sandbox");
        return owner;
    }

    // ---- tools

    public Map<String, Object> tools(Principal principal) {
        User u = user(principal);
        Optional<Role> role = permissions.role(u.role());
        ToolCatalogView.Catalog c = role.map(r -> catalog.forUser(r, u))
                .orElse(new ToolCatalogView.Catalog(List.of(), List.of(), List.of()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tools", c.tools());
        out.put("mcp", c.mcp());
        out.put("api", c.api());
        out.put("disabled", u.disabledTools());
        return out;
    }

    public void setTools(Map<String, Object> body, Principal principal) {
        User u = user(principal);
        List<String> disabled = strings(body, "disabled");
        if (disabled == null) throw new ApiException(400, "'disabled' must be an array of strings");
        List<String> kept = permissions.role(u.role())
                .map(r -> catalog.keepMeaningful(r, disabled)).orElse(List.of());
        users.setDisabledTools(u.id(), kept);
    }

    // ---- skills

    /** Whether the user's role and settings let them use the {@code skill} tool at all. */
    private boolean canUseSkills(User u) {
        HarnessTool skill = harness.tools().get("skill");
        if (skill == null) skill = new SimpleTool("skill", "", null, "Skills", ToolKind.READ_ONLY, (c, i) -> "");
        HarnessTool tool = skill;
        return permissions.role(u.role())
                .map(r -> Permissions.policyOf(r, u, null, InstructionRepository.NONE).allows(tool)).orElse(false);
    }

    private Set<String> sharedNames() {
        Set<String> out = new HashSet<>();
        harness.skills().all().forEach(s -> out.add(s.name()));
        skills.global().forEach(s -> out.add(s.name()));
        return out;
    }

    public Map<String, Object> skillList(Principal principal) {
        User u = user(principal);
        Set<String> off = new HashSet<>(u.disabledSkills());
        List<Map<String, Object>> list = new ArrayList<>();
        Set<String> shared = new HashSet<>();
        for (SkillCatalog.Skill s : harness.skills().all()) {
            shared.add(s.name());
            list.add(entry(s.name(), s.description(), "settings", !off.contains(s.name()), false));
        }
        for (SkillRepository.Skill s : skills.global()) {
            boolean shadowed = shared.contains(s.name());
            shared.add(s.name());
            list.add(entry(s.name(), s.description(), "global", !off.contains(s.name()), shadowed));
        }
        for (SkillRepository.Skill s : skills.own(u.id())) {
            list.add(entry(s.name(), s.description(), "own", !off.contains(s.name()), shared.contains(s.name())));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("usable", canUseSkills(u));
        out.put("skills", list);
        return out;
    }

    private static Map<String, Object> entry(String name, String description, String source, boolean enabled,
                                             boolean shadowed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("description", description == null ? "" : description);
        m.put("source", source);
        m.put("enabled", enabled);
        m.put("shadowed", shadowed);
        return m;
    }

    public Map<String, Object> skill(String name, Principal principal) {
        User u = user(principal);
        Optional<SkillRepository.Skill> own = skills.findOwn(u.id(), name);
        if (own.isPresent()) return body(own.get(), "own");
        Optional<SkillRepository.Skill> global = skills.findGlobal(name);
        if (global.isPresent()) return body(global.get(), "global");
        for (SkillCatalog.Skill s : harness.skills().all()) {
            if (s.name().equals(name)) {
                try {
                    String text = s.text().read();
                    return Map.of("name", s.name(), "description", s.description(),
                            "source", "settings", "content", text);
                } catch (java.io.IOException e) {
                    throw new ApiException(404, "Skill file unreadable: " + name);
                }
            }
        }
        throw new ApiException(404, "Unknown skill " + name);
    }

    static Map<String, Object> body(SkillRepository.Skill s, String source) {
        return Map.of("name", s.name(), "description", s.description(), "source", source, "content", s.content());
    }

    public void setEnabledSkills(Map<String, Object> body, Principal principal) {
        User u = user(principal);
        List<String> disabled = strings(body, "disabled");
        if (disabled == null) throw new ApiException(400, "'disabled' must be an array of strings");
        Set<String> known = sharedNames();
        skills.own(u.id()).forEach(s -> known.add(s.name()));
        users.setDisabledSkills(u.id(), disabled.stream().filter(known::contains).distinct().toList());
    }

    /** Creates an own skill: answers 201 with it. */
    public Reply<Map<String, Object>> createSkill(Map<String, Object> body, Principal principal) {
        User u = user(principal);
        if (!canUseSkills(u)) throw new ApiException(403, "Skills are not available to your role");
        String name = Api.text(body, "name");
        if (!SkillRepository.validName(name)) {
            throw new ApiException(400, "Skill name: 1-64 of a-z, 0-9, '_' and '-'");
        }
        if (sharedNames().contains(name) || skills.findOwn(u.id(), name).isPresent()) {
            throw new ApiException(409, "A skill named " + name + " exists");
        }
        if (skills.own(u.id()).size() >= SkillRepository.MAX_OWN) {
            throw new ApiException(409, "At most " + SkillRepository.MAX_OWN + " skills per user");
        }
        return Reply.status(201, write(u.id(), name, body));
    }

    public Map<String, Object> updateSkill(String name, Map<String, Object> body, Principal principal) {
        User u = user(principal);
        if (skills.findOwn(u.id(), name).isEmpty()) {
            throw sharedNames().contains(name) ? new ApiException(403, "Only your own skills can be edited")
                    : new ApiException(404, "Unknown skill " + name);
        }
        if (!canUseSkills(u)) throw new ApiException(403, "Skills are not available to your role");
        return write(u.id(), name, body);
    }

    private Map<String, Object> write(String userId, String name, Map<String, Object> body) {
        try {
            SkillRepository.Skill s = skills.writeOwn(userId, name, Api.text(body, "description"),
                    Api.text(body, "content"));
            return body(s, "own");
        } catch (SkillRepository.SkillTooLargeException e) {
            throw new ApiException(413, e.getMessage());
        }
    }

    public void deleteSkill(String name, Principal principal) {
        User u = user(principal);
        if (!skills.deleteOwn(u.id(), name)) {
            throw sharedNames().contains(name) ? new ApiException(403, "Only your own skills can be deleted")
                    : new ApiException(404, "Unknown skill " + name);
        }
        if (u.disabledSkills().contains(name) && !sharedNames().contains(name)) {
            users.setDisabledSkills(u.id(), u.disabledSkills().stream().filter(n -> !n.equals(name)).toList());
        }
    }

    /** A list of strings from the body; null when absent or not such a list. */
    static List<String> strings(Map<String, Object> body, String key) {
        if (body == null || !(body.get(key) instanceof List<?> list)) return null;
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof String s)) return null;
            out.add(s);
        }
        return out.size() > 1000 ? null : out;
    }
}
