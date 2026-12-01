package org.kendar.llm.web.commons.users;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleSandbox;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Migration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds the users whose container scope changes when a role is edited or a user picks another scope, and moves their
 * workspaces (see {@link org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor#migrateScope}). The caller warns
 * first and asks for confirmation: a change moves only the workspace, installed packages and other container state
 * are lost.
 */
public final class ScopeMigration {

    /** One user whose scope changes. */
    public record Change(String userId, String from, String to) {
    }

    private final UserRepository users;
    private final AgentHarness harness;
    private final SandboxBackend backend;

    public ScopeMigration(UserRepository users, AgentHarness harness, SandboxBackend backend) {
        this.users = users;
        this.harness = harness;
        this.backend = backend;
    }

    /** The container scope of a user under a sandbox: null when it has no container. */
    private String scopeOf(RoleSandbox rs, User u) {
        RoleSandbox s = rs.forUserChoice(Permissions.scopeChoiceOf(u));
        if (!s.kind().docker()) return null;
        return s.scope() != null ? s.scope() : backend.defaultScope();
    }

    /** The users of {@code role} whose scope differs between its stored sandbox and {@code next}. */
    public List<Change> changes(Role current, Role next) {
        List<Change> out = new ArrayList<>();
        if (current == null) return out;
        for (User u : users.all()) {
            if (!current.name().equals(u.role())) continue;
            String from = scopeOf(current.sandbox(), u);
            String to = scopeOf(next.sandbox(), u);
            if (from != null && to != null && !from.equals(to)) out.add(new Change(u.id(), from, to));
        }
        return out;
    }

    /** The change of one user who picks {@code choice} among the scopes of their role; empty when none. */
    public List<Change> change(User u, RoleSandbox sandbox, String choice) {
        String from = scopeOf(sandbox, u);
        String to = scopeOf(sandbox.forUserChoice(choice), withoutChoice(u));
        return from != null && to != null && !from.equals(to) ? List.of(new Change(u.id(), from, to)) : List.of();
    }

    private static User withoutChoice(User u) {
        return new User(u.id(), u.name(), u.role(), u.credentials(), u.password(), u.disabledTools(),
                u.disabledSkills(), u.externalId(), u.email(), Permissions.withScopeChoice(u.settings(), null),
                u.limits(), u.flowTools(), u.expiresAt());
    }

    /** Moves the workspaces of the users; the report keys are user ids. */
    public Map<String, Migration> run(List<Change> changes) {
        Map<String, Migration> out = new LinkedHashMap<>();
        for (Change c : changes) {
            List<String> chats = harness.sessions().list(c.userId()).stream().map(ChatSessionData::chatId).toList();
            out.put(c.userId(), backend.migrate(c.userId(), chats, c.from(), c.to()));
        }
        return out;
    }

    /** What the answer of the API says about a run: {@code {userId: {migrated, failed, overQuota}}}. */
    public static Map<String, Object> view(Map<String, Migration> report) {
        Map<String, Object> out = new LinkedHashMap<>();
        report.forEach((u, m) -> out.put(u, Map.of("migrated", m.migrated(), "failed", m.failed(), "overQuota", m.overQuota())));
        return out;
    }
}
