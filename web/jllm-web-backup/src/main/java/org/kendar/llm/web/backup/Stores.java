package org.kendar.llm.web.backup;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.TokenStore;
import org.kendar.llm.harness.identity.LoginSessionRepository;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.web.commons.users.Permissions;
import org.kendar.llm.web.commons.users.SandboxBackend;

/**
 * What a backup reads and a restore writes, all through the repository interfaces: the virtual configuration
 * (settings document, instructions, agents, plugin storage), the stored settings, roles, users, skills, tokens, the
 * chats and workspaces of the harness and the container runner's workspace backups.
 *
 * @param storeKind {@code file} or {@code sql}: the kind of store the data lives in (the archive records it)
 */
public record Stores(AgentHarness harness, VirtualConfigProvider config, SettingsSink sink, Permissions permissions,
                     UserRepository users, SkillRepository skills, LoginSessionRepository sessions, TokenStore tokens,
                     SandboxBackend sandbox, String storeKind) {

    /** The store kind of a settings sink: {@code sql} when it names a SQL table, else {@code file}. */
    public static String kindOf(SettingsSink sink) {
        String o = sink.origin();
        return o != null && o.startsWith("sql") ? "sql" : "file";
    }
}
