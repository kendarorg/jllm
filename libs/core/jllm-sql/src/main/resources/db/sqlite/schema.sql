-- jllm-sql schema, SQLite dialect. Idempotent: two instances may apply it together. Timestamps: epoch milliseconds (sessions) or epoch nanoseconds (chats).
CREATE TABLE IF NOT EXISTS roles (
    name      TEXT PRIMARY KEY,
    read_only INTEGER NOT NULL DEFAULT 0,
    approval  TEXT NOT NULL DEFAULT 'ask',
    unattended INTEGER NOT NULL DEFAULT 0,
    settings TEXT
);
CREATE TABLE IF NOT EXISTS role_tools (
    role    TEXT NOT NULL REFERENCES roles(name) ON DELETE CASCADE,
    ord     INTEGER NOT NULL,
    pattern TEXT NOT NULL,
    PRIMARY KEY (role, ord)
);
CREATE TABLE IF NOT EXISTS role_permissions (
    role       TEXT NOT NULL REFERENCES roles(name) ON DELETE CASCADE,
    ord        INTEGER NOT NULL,
    pattern    TEXT NOT NULL,
    permission TEXT NOT NULL,
    PRIMARY KEY (role, ord)
);
-- The fixed admin role always has its row: users reference roles (ON DELETE RESTRICT) and admin users need it.
INSERT OR IGNORE INTO roles (name, read_only, approval) VALUES ('admin', 0, 'ask');
INSERT OR IGNORE INTO role_tools (role, ord, pattern) VALUES ('admin', 0, '*');
CREATE TABLE IF NOT EXISTS users (
    id            TEXT PRIMARY KEY,
    name          TEXT NOT NULL,
    role          TEXT NOT NULL REFERENCES roles(name) ON DELETE RESTRICT,
    password_hash TEXT,
    external_id   TEXT,
    email         TEXT,
    settings      TEXT,
    run_limits    TEXT,
    flow_tools    TEXT,
    expires_at    BIGINT
);
CREATE INDEX IF NOT EXISTS idx_users_external ON users(external_id);
CREATE INDEX IF NOT EXISTS idx_users_email ON users(email);
CREATE TABLE IF NOT EXISTS user_credentials (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    source  TEXT NOT NULL,
    header  TEXT NOT NULL,
    value   TEXT NOT NULL,
    PRIMARY KEY (user_id, source, header)
);
CREATE TABLE IF NOT EXISTS user_disabled_tools (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    ord     INTEGER NOT NULL,
    pattern TEXT NOT NULL,
    PRIMARY KEY (user_id, ord)
);
CREATE TABLE IF NOT EXISTS user_disabled_skills (
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    ord     INTEGER NOT NULL,
    name    TEXT NOT NULL,
    PRIMARY KEY (user_id, ord)
);
CREATE TABLE IF NOT EXISTS skills (
    owner_id    TEXT NOT NULL,
    name        TEXT NOT NULL,
    description TEXT NOT NULL,
    content     TEXT NOT NULL,
    PRIMARY KEY (owner_id, name)
);
CREATE TABLE IF NOT EXISTS login_sessions (
    token_hash TEXT PRIMARY KEY,
    user_id    TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    not_after  INTEGER
);
CREATE INDEX IF NOT EXISTS idx_sessions_user ON login_sessions(user_id);
CREATE INDEX IF NOT EXISTS idx_sessions_expires ON login_sessions(expires_at);
CREATE TABLE IF NOT EXISTS oauth_tokens (
    principal_id TEXT NOT NULL,
    name         TEXT NOT NULL,
    payload      TEXT NOT NULL,
    version      INTEGER NOT NULL,
    PRIMARY KEY (principal_id, name)
);
CREATE TABLE IF NOT EXISTS settings_layer (
    kind   TEXT PRIMARY KEY,
    origin TEXT NOT NULL,
    doc    TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS settings_section (
    name TEXT PRIMARY KEY,
    doc  TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS instructions (
    scope    TEXT NOT NULL,
    owner_id TEXT NOT NULL,
    name     TEXT NOT NULL,
    content  TEXT NOT NULL,
    PRIMARY KEY (scope, owner_id, name)
);
CREATE TABLE IF NOT EXISTS agents (
    name TEXT NOT NULL PRIMARY KEY,
    doc  TEXT NOT NULL
);
-- The backup of a removed sandbox container: one row per owner (chat/<id> or user/<id>); snapshot is the id of the
-- workspace snapshot taken with it (in the snapshot store), image the docker commit of the container.
CREATE TABLE IF NOT EXISTS sandbox_backups (
    owner_key   TEXT PRIMARY KEY,
    image       TEXT,
    snapshot    TEXT NOT NULL,
    docker_host TEXT NOT NULL,
    created_at  INTEGER NOT NULL,
    expires_at  INTEGER NOT NULL,
    user_id     TEXT
);
-- The workspace snapshot of a conversation step: the snapshot (owner and id in the snapshot store) and the chat step it
-- matches (the number of messages of the chat), with its size, what it added to the store and how long it took.
CREATE TABLE IF NOT EXISTS workspace_snapshots (
    owner_key   TEXT NOT NULL,
    snapshot_id TEXT NOT NULL,
    chat_id     TEXT NOT NULL,
    step        INTEGER NOT NULL,
    reason      TEXT NOT NULL,
    backend     TEXT NOT NULL,
    created_at  INTEGER NOT NULL,
    size_bytes  INTEGER NOT NULL,
    added_bytes INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL,
    PRIMARY KEY (owner_key, snapshot_id)
);
CREATE INDEX IF NOT EXISTS idx_wsnap_chat ON workspace_snapshots(chat_id);
CREATE TABLE IF NOT EXISTS chats (
    chat_id                 TEXT PRIMARY KEY,
    agent_id                TEXT,
    title                   TEXT,
    mode                    TEXT,
    tool_groups             TEXT,
    input_tokens            INTEGER NOT NULL,
    output_tokens           INTEGER NOT NULL,
    cache_read_tokens       INTEGER NOT NULL,
    cache_creation_tokens   INTEGER NOT NULL,
    created_at              INTEGER NOT NULL,
    updated_at              INTEGER NOT NULL,
    message_count           INTEGER NOT NULL,
    qualifier_input_tokens  INTEGER NOT NULL,
    qualifier_output_tokens INTEGER NOT NULL,
    principal               TEXT,
    chat_tools              TEXT,
    tainted_tool_uses       TEXT,
    cost_usd                REAL NOT NULL DEFAULT 0,
    reasoning_tokens        INTEGER NOT NULL DEFAULT 0,
    estimated_reasoning_tokens INTEGER NOT NULL DEFAULT 0,
    unpriced_turns          INTEGER NOT NULL DEFAULT 0,
    version                 INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS idx_chats_updated ON chats(updated_at);
CREATE INDEX IF NOT EXISTS idx_chats_principal ON chats(principal, updated_at);
CREATE TABLE IF NOT EXISTS chat_log (
    chat_id  TEXT PRIMARY KEY,
    messages TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS chat_state (
    chat_id TEXT NOT NULL,
    name    TEXT NOT NULL,
    doc     TEXT NOT NULL,
    PRIMARY KEY (chat_id, name)
);
CREATE TABLE IF NOT EXISTS mnemonic_state (
    chat_id   TEXT NOT NULL,
    agent_key TEXT NOT NULL,
    doc       TEXT NOT NULL,
    PRIMARY KEY (chat_id, agent_key)
);
CREATE TABLE IF NOT EXISTS subagent_runs (
    id                    TEXT PRIMARY KEY,
    chat_id               TEXT NOT NULL,
    tool_use_id           TEXT,
    prompt                TEXT,
    messages_json         TEXT,
    answer                TEXT,
    status                TEXT,
    input_tokens          INTEGER NOT NULL,
    output_tokens         INTEGER NOT NULL,
    cache_read_tokens     INTEGER NOT NULL,
    cache_creation_tokens INTEGER NOT NULL,
    created_at            INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_runs_chat ON subagent_runs(chat_id, created_at);
CREATE TABLE IF NOT EXISTS plugin_docs (
    plugin_id  TEXT NOT NULL,
    owner      TEXT NOT NULL,
    collection TEXT NOT NULL,
    doc_id     TEXT NOT NULL,
    doc        TEXT NOT NULL,
    PRIMARY KEY (plugin_id, owner, collection, doc_id)
);
-- The schema version (Schema.VERSION), written by the code; upgrades run the missing steps.
CREATE TABLE IF NOT EXISTS sandbox_leases (
    owner_key   TEXT PRIMARY KEY,
    container   TEXT NOT NULL,
    docker_host TEXT NOT NULL,
    node_id     TEXT NOT NULL,
    last_used   INTEGER NOT NULL,
    lease_until INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS user_spend (
    user_id        TEXT NOT NULL,
    period_key     TEXT NOT NULL,
    cost_usd       REAL NOT NULL DEFAULT 0,
    unpriced_turns INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, period_key)
);

CREATE TABLE IF NOT EXISTS audit_events (
    seq       INTEGER NOT NULL PRIMARY KEY,
    id        TEXT NOT NULL,
    at        INTEGER NOT NULL,
    actor     TEXT,
    action    TEXT NOT NULL,
    target    TEXT,
    detail    TEXT,
    node      TEXT,
    chat_id   TEXT,
    prev_hash TEXT,
    hash      TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_audit_at ON audit_events(at);
CREATE INDEX IF NOT EXISTS idx_audit_actor ON audit_events(actor);
CREATE INDEX IF NOT EXISTS idx_audit_action ON audit_events(action);

CREATE TABLE IF NOT EXISTS audit_forward (
    sink       TEXT NOT NULL PRIMARY KEY,
    last_seq   INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS schema_version (version INTEGER NOT NULL PRIMARY KEY);
