package org.kendar.llm.web.sql;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * The schema: {@code db/<dialect>/schema.sql} creates a new database at {@link #VERSION}; an older database is brought
 * up by the {@link #STEPS} above its recorded version, in order, under the schema lock (several instances may start
 * together). Each step is idempotent, so a step interrupted half way is run again. A database newer than this server
 * is refused. Statements end with {@code ;} at the end of a line; lines starting with {@code --} are comments.
 */
final class Schema {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Schema.class);

    /** A migration step: brings a database at {@code version - 1} to {@code version}. */
    record Step(int version, String what, java.util.function.Consumer<Database> apply) {
    }

    /** Every step, in order. Version 1 is the first released schema. */
    static final List<Step> STEPS = List.of(
            new Step(2, "settings columns of roles and users", Schema::settingsColumns),
            new Step(3, "settings_section table (the stored settings)", Schema::settingsSections),
            new Step(4, "not_after column of login_sessions (hard end of a sign-in)", Schema::sessionNotAfter),
            new Step(5, "instructions and agents tables, mcp_trust dropped (virtual configuration)",
                    Schema::virtualConfiguration),
            new Step(6, "unattended column of roles", Schema::roleUnattended),
            new Step(7, "run_limits column of users (per-user override of the run limits)", Schema::userRunLimits),
            new Step(8, "flow_tools column of users (the tools a user switched off per flow)", Schema::userFlowTools),
            new Step(9, "sandbox_backups table (backup record of a removed sandbox container)", Schema::sandboxBackups),
            new Step(10, "expires_at column of users (optional expiry, the sweep removes the user)", Schema::userExpiry),
            new Step(11, "sandbox_leases table (shared lease and last use of sandbox containers)", Schema::sandboxLeases),
            new Step(12, "cost_usd and unpriced_turns columns of chats (estimated cost per chat)", Schema::chatCost),
            new Step(13, "user_spend table (estimated cost per user and period, for the role budgets)",
                    Schema::userSpend),
            new Step(14, "audit_events table and its indexes (the audit trail, hash chained)", Schema::auditEvents),
            new Step(15, "workspace_snapshots table (snapshot of each conversation step); sandbox_backups.tarball "
                            + "renamed snapshot (the workspace is in the snapshot store)", Schema::workspaceSnapshots),
                    new Step(16, "reasoning_tokens and estimated_reasoning_tokens columns of chats (thinking tokens per chat)",
                            Schema::chatReasoning),
                    new Step(17, "audit_forward table (delivery cursor of each SIEM sink)", Schema::auditForward),
            new Step(18, "version column of chats (conditional saves: a stale writer is refused)", Schema::chatVersion));

    /** The version {@code schema.sql} creates: that of the last step. */
    static final int VERSION = STEPS.get(STEPS.size() - 1).version();

    private Schema() {
    }

    /** Creates the tables when missing, else runs the missing migration steps. */
    static void ensure(Database db) {
        if (!exists(db)) {
            db.locked(() -> {
                if (exists(db)) return null; // another instance created it while this one waited
                List<String> statements = statements(read(db.dialect()));
                db.run(tx -> {
                    for (String st : statements) tx.update(st);
                });
                setVersion(db, VERSION);
                return null;
            });
        }
        migrate(db);
    }

    /** Runs the steps above the recorded version. */
    static void migrate(Database db) {
        int at = version(db);
        if (at > VERSION) {
            throw new IllegalStateException("The database schema is version " + at + ", newer than this server ("
                    + VERSION + "): use a newer server");
        }
        if (at == VERSION) return;
        db.locked(() -> {
            int now = version(db); // another instance may have migrated meanwhile
            for (Step step : STEPS) {
                if (step.version() <= now) continue;
                log.info("Database schema: version {} to {} ({})", now, step.version(), step.what());
                step.apply().accept(db);
                setVersion(db, step.version());
                now = step.version();
            }
            return null;
        });
    }

    /** The recorded version; 1 when the table is empty (the first schema). */
    static int version(Database db) {
        int v = db.tx(tx -> tx.one("SELECT MAX(version) FROM schema_version", rs -> rs.getInt(1)).orElse(0));
        return v <= 0 ? 1 : v;
    }

    private static void setVersion(Database db, int version) {
        db.run(tx -> {
            tx.update("DELETE FROM schema_version");
            tx.update("INSERT INTO schema_version (version) VALUES (?)", version);
        });
    }

    /**
     * Version 2: {@code roles.settings} and {@code users.settings}, the free JSON of a role (its settings map) and of
     * a user (null = none).
     */
    private static void settingsColumns(Database db) {
        for (String table : List.of("roles", "users")) {
            if (columnExists(db, table, "settings")) continue;
            db.run(tx -> tx.update("ALTER TABLE " + table + " ADD COLUMN settings TEXT"));
        }
    }

    /**
     * Version 3: {@code settings_section(name, doc)}, the sections an administrator stores at runtime
     * ({@link SqlSettingsSink}). Its statement is the one of {@code schema.sql}.
     */
    private static void settingsSections(Database db) {
        if (columnExists(db, "settings_section", "name")) return;
        String create = statements(read(db.dialect())).stream()
                .filter(s -> s.matches("(?s)CREATE TABLE (IF NOT EXISTS )?settings_section .*")).findFirst()
                .orElseThrow(() -> new IllegalStateException("No settings_section in the schema of " + db.dialect()));
        db.run(tx -> tx.update(create));
    }

    /** Version 4: {@code login_sessions.not_after}, when a session ends whatever its use (null = no such limit). */
    private static void sessionNotAfter(Database db) {
        if (columnExists(db, "login_sessions", "not_after")) return;
        db.run(tx -> tx.update("ALTER TABLE login_sessions ADD COLUMN not_after BIGINT"));
    }

    /**
     * Version 5: {@code instructions} and {@code agents} (the virtual configuration, {@link SqlConfigProvider}); the
     * {@code mcp_trust} table goes: the web host has no project folder to trust. Statements are those of
     * {@code schema.sql}.
     */
    private static void virtualConfiguration(Database db) {
        for (String table : List.of("instructions", "agents")) {
            if (columnExists(db, table, "name")) continue;
            String create = statements(read(db.dialect())).stream()
                    .filter(s -> s.matches("(?s)CREATE TABLE (IF NOT EXISTS )?" + table + " .*")).findFirst()
                    .orElseThrow(() -> new IllegalStateException("No " + table + " in the schema of " + db.dialect()));
            db.run(tx -> tx.update(create));
        }
        db.run(tx -> tx.update("DROP TABLE IF EXISTS mcp_trust"));
    }

    /** Version 6: {@code roles.unattended}, 1 when nobody answers the role's questions (needs approval whitelist). */
    private static void roleUnattended(Database db) {
        if (columnExists(db, "roles", "unattended")) return;
        db.run(tx -> tx.update("ALTER TABLE roles ADD COLUMN unattended INTEGER NOT NULL DEFAULT 0"));
    }

    /** Version 7: {@code users.run_limits}, the JSON of the user's {@code UserLimits} (null = no override). */
    private static void userRunLimits(Database db) {
        if (columnExists(db, "users", "run_limits")) return;
        db.run(tx -> tx.update("ALTER TABLE users ADD COLUMN run_limits TEXT"));
    }

    /** Version 10: {@code users.expires_at}, epoch milliseconds after which the user is swept (null = never). */
    private static void userExpiry(Database db) {
        if (columnExists(db, "users", "expires_at")) return;
        db.run(tx -> tx.update("ALTER TABLE users ADD COLUMN expires_at BIGINT"));
    }

    /** Version 8: {@code users.flow_tools}, the JSON of the user's {@code FlowToolSwitches} (null = nothing switched off). */
    private static void userFlowTools(Database db) {
        if (columnExists(db, "users", "flow_tools")) return;
        db.run(tx -> tx.update("ALTER TABLE users ADD COLUMN flow_tools TEXT"));
    }

    /**
     * Version 9: {@code sandbox_backups}, one row per owner of a sandbox container ({@code chat/<id>} or
     * {@code user/<id>}): image, snapshot id (column tarball until version 15), docker host, timestamps, user ({@link SqlBackupRecordStore}).
     * Its statement is the one of {@code schema.sql}.
     */
    private static void sandboxBackups(Database db) {
        if (columnExists(db, "sandbox_backups", "owner_key")) return;
        String create = statements(read(db.dialect())).stream()
                .filter(s -> s.matches("(?s)CREATE TABLE (IF NOT EXISTS )?sandbox_backups .*")).findFirst()
                .orElseThrow(() -> new IllegalStateException("No sandbox_backups in the schema of " + db.dialect()));
        db.run(tx -> tx.update(create));
    }

    /** Version 11: {@code sandbox_leases} ({@link SqlSandboxLeaseStore}); its statement is the one of {@code schema.sql}. */
    private static void sandboxLeases(Database db) {
        if (columnExists(db, "sandbox_leases", "owner_key")) return;
        String create = statements(read(db.dialect())).stream()
                .filter(s -> s.matches("(?s)CREATE TABLE (IF NOT EXISTS )?sandbox_leases .*")).findFirst()
                .orElseThrow(() -> new IllegalStateException("No sandbox_leases in the schema of " + db.dialect()));
        db.run(tx -> tx.update(create));
    }

    /** Version 12: {@code chats.cost_usd} and {@code chats.unpriced_turns}, the chat's estimated cost (0 on older chats). */
    private static void chatCost(Database db) {
        String real = switch (db.dialect()) {
            case SQLITE -> "REAL";
            case MYSQL -> "DOUBLE";
            case POSTGRES -> "DOUBLE PRECISION";
        };
        if (!columnExists(db, "chats", "cost_usd")) {
            db.run(tx -> tx.update("ALTER TABLE chats ADD COLUMN cost_usd " + real + " NOT NULL DEFAULT 0"));
        }
        if (!columnExists(db, "chats", "unpriced_turns")) {
            db.run(tx -> tx.update("ALTER TABLE chats ADD COLUMN unpriced_turns INTEGER NOT NULL DEFAULT 0"));
        }
    }

    /** Version 13: {@code user_spend} ({@link SqlSpendingManager}); its statement is the one of {@code schema.sql}. */
    private static void userSpend(Database db) {
        if (columnExists(db, "user_spend", "user_id")) return;
        String create = statements(read(db.dialect())).stream()
                .filter(s -> s.matches("(?s)CREATE TABLE (IF NOT EXISTS )?user_spend .*")).findFirst()
                .orElseThrow(() -> new IllegalStateException("No user_spend in the schema of " + db.dialect()));
        db.run(tx -> tx.update(create));
    }

    /**
     * Version 14: {@code audit_events} ({@link SqlAuditStore}) and its indexes on {@code at}, {@code actor} and
     * {@code action}; the statements are those of {@code schema.sql}.
     */
    private static void auditEvents(Database db) {
        if (columnExists(db, "audit_events", "seq")) return;
        List<String> statements = statements(read(db.dialect())).stream()
                .filter(s -> s.matches("(?s)CREATE TABLE (IF NOT EXISTS )?audit_events .*")
                        || s.matches("(?s)CREATE INDEX (IF NOT EXISTS )?\\w+ ON audit_events\\b.*"))
                .toList();
        if (statements.isEmpty()) throw new IllegalStateException("No audit_events in the schema of " + db.dialect());
        db.run(tx -> statements.forEach(tx::update));
    }

    /**
     * Version 15: {@code workspace_snapshots} ({@link SqlSnapshotLinks}) and its index on {@code chat_id}, the
     * statements of {@code schema.sql}; {@code sandbox_backups.tarball} becomes {@code snapshot}. The value of a
     * former row is a tarball key, not a snapshot id: such a row only keeps its image and retention (the tarballs move
     * into the snapshot store at start, see {@code RemoteExecSandboxExecutor.importTarballs}).
     */
    private static void workspaceSnapshots(Database db) {
        if (!columnExists(db, "workspace_snapshots", "snapshot_id")) {
            List<String> statements = statements(read(db.dialect())).stream()
                    .filter(s -> s.matches("(?s)CREATE TABLE (IF NOT EXISTS )?workspace_snapshots .*")
                            || s.matches("(?s)CREATE INDEX (IF NOT EXISTS )?\\w+ ON workspace_snapshots\\b.*"))
                    .toList();
            if (statements.isEmpty()) throw new IllegalStateException("No workspace_snapshots in the schema of " + db.dialect());
            db.run(tx -> statements.forEach(tx::update));
        }
        if (columnExists(db, "sandbox_backups", "tarball")) {
            db.run(tx -> tx.update("ALTER TABLE sandbox_backups RENAME COLUMN tarball TO snapshot"));
        }
    }

    /** Version 16: {@code chats.reasoning_tokens} and {@code chats.estimated_reasoning_tokens} (0 on older chats). */
    private static void chatReasoning(Database db) {
        for (String column : List.of("reasoning_tokens", "estimated_reasoning_tokens")) {
            if (columnExists(db, "chats", column)) continue;
            db.run(tx -> tx.update("ALTER TABLE chats ADD COLUMN " + column + " BIGINT NOT NULL DEFAULT 0"));
        }
    }

    /**
     * Version 17: {@code audit_forward} ({@link SqlAuditStore}), the last {@code seq} each SIEM sink delivered; its
     * statement is the one of {@code schema.sql}.
     */
    private static void auditForward(Database db) {
        if (columnExists(db, "audit_forward", "sink")) return;
        String create = statements(read(db.dialect())).stream()
                .filter(s -> s.matches("(?s)CREATE TABLE (IF NOT EXISTS )?audit_forward .*")).findFirst()
                .orElseThrow(() -> new IllegalStateException("No audit_forward in the schema of " + db.dialect()));
        db.run(tx -> tx.update(create));
    }

    /**
     * Version 18: {@code chats.version}, raised by every save of the chat; a save names the version it read and is
     * refused when the row moved on ({@link SqlChatStores.Sessions#save}). Existing chats start at 1.
     */
    private static void chatVersion(Database db) {
        if (columnExists(db, "chats", "version")) return;
        db.run(tx -> tx.update("ALTER TABLE chats ADD COLUMN version BIGINT NOT NULL DEFAULT 1"));
    }

    private static boolean columnExists(Database db, String table, String column) {
        try (Connection c = db.dataSource().getConnection(); var st = c.createStatement()) {
            st.executeQuery("SELECT " + column + " FROM " + table + " WHERE 1 = 0").close();
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    private static boolean exists(Database db) {
        try (Connection c = db.dataSource().getConnection(); var st = c.createStatement()) {
            st.executeQuery("SELECT 1 FROM users WHERE 1 = 0").close();
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    static List<String> statements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : script.split("\\R")) {
            if (line.strip().startsWith("--")) continue;
            cur.append(line).append('\n');
            if (line.stripTrailing().endsWith(";")) {
                String st = cur.toString().strip();
                out.add(st.substring(0, st.length() - 1));
                cur.setLength(0);
            }
        }
        if (!cur.toString().isBlank()) out.add(cur.toString().strip());
        return out;
    }

    static String read(Dialect d) {
        String path = "db/" + d.dir() + "/schema.sql";
        try (InputStream in = Schema.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("Missing schema resource " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + path, e);
        }
    }
}
