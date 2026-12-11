# Governance and audit

How to see, approve, block and record what the agent does. Three mechanisms, all in the library: **events**, **hooks**
and **ports**.

## Events

A front end follows a chat with `subscribe(chatId, fromSeq, listener)`. Events are numbered, so a client that
reconnects asks for the ones it missed. Types include `text`, `tool_call`, `tool_result`, `approval_request` and
`run_finished`; the contract is in [USAGE](../reference/usage.md). An audit log or a message bus needs nothing more
than a listener.

## Approvals

`approval_request` carries the tool, a preview of the call and the kind of question (`tool`, `host`,
`insecure_cert`, `context`). Your UI answers with `resolveApproval(...)`, once or for the rest of the chat. Because
approvals are events, you can route them to a chat app, a ticket or a four-eyes procedure without changing the
harness. A run that cannot ask is refused, never auto-approved.

## Hooks

| Hook | Typical use |
|---|---|
| `PRE_TOOL` | deny by policy, rewrite input (proxy a URL, add a tenant id), redact |
| `POST_TOOL` | add context, record the result, flag errors |
| `POST_LLM` | audit trail of model output; `durationMs` and `usage` for tracing |
| `STOP` | verify before the agent may finish (run tests, an LLM judge) |
| `AUDIT` | audit trail of admin changes (role scope, tools and permissions, docker hosts, images, user role, expiry and deletion) and of sandbox lifecycle events (`sandbox.start`, `.stop`, `.backup`, `.remove`, `.drop`, `.sweep`) and of the LiteLLM keys (`litellm.key.create`, `litellm.key.update`, `litellm.key.delete`, `litellm.sync`, `litellm.sync.failed`; details never hold a key, [LiteLLM](../guides/litellm.md#audit)), of sign-in and sign-out (`auth.signin`, `auth.signin.failed`, `auth.signout`) and of approvals (`approval.granted`, `approval.denied`) and of failovers (`run.failover`): `action`, `actor`, `target`, `detail`, `chatId` for an approval; kept by the [audit store](#audit-store), other hooks may forward it ([sandbox guide](../guides/sandbox.md#audit-and-metrics)) |
| `ROLE_CHANGED` | audit trail of role changes made at sign-in by the [IdP role mapping](idp-role-mapping.md) (`user`, `from`, `to`, `group`) |

```java
builder.beforeToolCall(ctx -> policy.allows(ctx.tool(), ctx.input())
                ? HookResult.allow() : HookResult.deny("blocked by policy 14"))
       .afterToolCall(ctx -> { audit.record(ctx.chatId(), ctx.tool(), ctx.input(), ctx.isError()); return HookResult.allow(); });
```

A denial reaches the model as `Denied by a hook: <reason>`, followed by an instruction not to reach the same result
another way (no other tool, no shell command) and to report the denial to the user.

## Audit store

The audit plugin (`plugins/jllm-audit`, `AuditPlugin`) writes the audit trail to an `AuditStore`
(`org.kendar.llm.harness.audit` in `jllm-commons`, so the CLI and the library can use it too). jllm-web installs it
and chooses the store with `jllm.audit.store`.

### What is recorded

| Action | From | Actor | Target | Detail |
|---|---|---|---|---|
| admin changes, sandbox, LiteLLM keys, user deletion | `AUDIT` | administrator or `system` | role, user, container | what changed, never a secret |
| `auth.signin` | password or OIDC sign-in | the user | the user | `password` or `oidc`, client address |
| `auth.signin.failed` | refused sign-in (wrong password, lock, OIDC error) | `anonymous` | the login only when such a user exists, else empty | method, reason, client address |
| `auth.signout` | sign-out | the user | the user | |
| `approval.granted`, `approval.denied` | every approval dialog answered, timed out or cancelled | the chat's user | dialog type (`tool`, `host`, `sandbox`, `context`, ...) | dialog title (tool name, host), `user`, `timeout`, `cancelled` or `error`, and whether it was granted for the chat or folder |
| `run.failover` | a node took over the run of a node that died | the chat's user | the chat | the dead node, `resumed`, `restarted` or `finished`, whether the workspace was put back to a step, the number of interrupted calls |
| `role.changed` | `ROLE_CHANGED` (IdP role mapping) | `idp` | the user | from, to, group, reason |
| `tool.call` | `POST_TOOL` | the chat's user | the tool | `ok` or `error`, duration, `from run_js` for script calls |
| `run.start`, `run.end` | `PRE_AGENT`, `POST_AGENT` | the chat's user | `main` or the sub-agent | `ok` or `error` at the end |

Every record also has an id, the time (UTC, milliseconds), the node (`jllm.audit.node`, default the host name) and the
chat id when there is one. **Not recorded by default**: tool arguments, tool output, prompts, model answers, approval
previews, passwords, tokens and keys. A refused sign-in names the login only when that user exists, so a password
typed into the login field does not end up in the trail. `jllm.audit.toolArgs=true` adds the arguments of tool calls,
cut to 1000 characters; they may hold personal data or secrets the model put in a command, so turn it on only when
the trail is protected as well as the chats. Fields are cut to 255 characters, the detail to 2000.

### Settings

| Setting | Default | Meaning |
|---|---|---|
| `jllm.audit.store` | the kind of `jllm.store` | `none`, `file` or `sql`; `sql` needs `jllm.store=sql`, `file` works with either store |
| `jllm.audit.dir` | `<jllm.webauth-dir>/audit` | directory of the file store |
| `jllm.audit.retentionDays` | 365 | days records are kept, 0 = forever; swept once a day (first sweep a minute after start) |
| `jllm.audit.toolArgs` | false | record tool call arguments (cut) |
| `jllm.audit.onFull` | `block` | full queue: `block` waits for room (nothing lost); `drop` drops the record, counts it and logs a WARN at most once a minute |
| `jllm.audit.queue` | 10000 | records waiting for the writer |
| `jllm.audit.node` | host name | node name written in each record |

A wrong value stops the start. Records are queued by the hooks and written by one thread in batches; the queue is
written before the server stops (up to 10 s). A failed write is logged at WARN and counted (`failures` in the verify
answer); it never fails the request that raised the event.

### Stores

- **File** (`FileAuditStore`): one JSON line per record, one file per day (UTC), `audit-YYYY-MM-DD.jsonl`, append
  only, LF line ends on every system, forced to disk after each batch. One server writes a directory; with several
  nodes use the SQL store.
- **SQL** (`SqlAuditStore`): table `audit_events` (SQLite, MySQL, PostgreSQL; created by schema step 14), indexes
  on `at`, `actor` and `action`. The application only inserts; rows leave only through retention. Several nodes can
  write the same table.

Both stores chain the records: each record carries the SHA-256 of the record before it (`prev`, column `prev_hash`),
computed over a canonical JSON line of the record. Changing, removing or inserting a record in the middle breaks the
chain, and `GET /api/admin/audit/verify` names the first record where it breaks. The chain has no secret key: someone
who can write the files or the table can rewrite everything after a point, and removing the newest records is not
detected. Forward the trail to a system outside their reach (a SIEM, write-once storage) when that matters; see
[SIEM forwarding](#siem-forwarding).

### SIEM forwarding

The `jllm-audit-siem` module (`plugins/jllm-audit-siem`) is wired into `jllm-web` through the `jllm.audit.siem.*`
settings below; with `type` unset (`none`) no sink exists and nothing is forwarded. Outside `jllm-web` you wrap the
`AuditStore` yourself. `ForwardingAuditStore` writes the real store first, then ships the same records from a
background thread, so a SIEM outage never fails `append`.

```java
AuditStore store = new ForwardingAuditStore(realStore,
        new SplunkHecSink(URI.create("https://splunk:8088/services/collector/event"), token, "audit", null),
        ForwardingAuditStore.Options.defaults());
```

| Sink | Wire format |
|---|---|
| `SplunkHecSink` | HEC envelopes, `Authorization: Splunk <token>`, indexed field `audit_id` |
| `ElasticBulkSink` | `_bulk` ndjson, `index` op, `_id` = record id, `Authorization: ApiKey` |
| `HttpJsonSink` | ndjson POST to any URL, optional headers |
| `SyslogSink` | RFC 5424 over UDP, TCP or TLS (TCP/TLS octet-counting framing) |

Delivery is at-least-once: a failed batch is retried with backoff up to `maxAttempts`, then given up. The forwarder
skips a record id (UUID v7) it already queued (last 50000); for the rest the SIEM de-duplicates: Elastic uses the id as
the document id, Splunk searches on `audit_id`. Records already in the store when forwarding starts are not sent.
Counters: `forwarded()`, `forwardFailures()` (given up), `dropped()` (queue full, unless `blockOnFull`),
`duplicates()` (skipped repeats); `failures()` is the underlying store's.

Settings: `SiemSinks.wrap(store, settings)` builds the forwarder from a map of `jllm.audit.siem.*` keys (the store
itself when `type` is `none`); a wrong value throws, naming the key.

| Setting | Default | Meaning |
|---|---|---|
| `jllm.audit.siem.type` | `none` | `none`, `splunk`, `elastic`, `syslog`, `http` |
| `jllm.audit.siem.url` | | splunk: HEC event endpoint; elastic: cluster; http: endpoint |
| `jllm.audit.siem.token` | | splunk: HEC token (required); elastic: API key; http: `Authorization` value |
| `jllm.audit.siem.index` | `jllm-audit` (elastic) | Splunk or Elastic index |
| `jllm.audit.siem.sourcetype` | `jllm:audit` | Splunk |
| `jllm.audit.siem.host`, `port` | port 514 (6514 with tls) | syslog |
| `jllm.audit.siem.transport` | `tcp` | syslog: `udp`, `tcp`, `tls` |
| `jllm.audit.siem.app` | `jllm` | syslog app name |
| `jllm.audit.siem.queue`, `batch`, `attempts`, `backoffMs` | 10000, 100, 5, 500 | forwarder options |
| `jllm.audit.siem.onFull` | `drop` | `drop` or `block` |

### Retention

Retention removes records older than `retentionDays`. The file store deletes whole day files, so a day file stays
until its last record is old enough; the SQL store deletes a contiguous prefix by sequence number (not by each node's
clock, which may be skewed). Both always keep the newest file or row as the chain anchor, even when it is older than
the cutoff. The oldest record left becomes the start of the chain, so verify stays valid after a purge. A file torn by a
crash or a failed write is repaired on start (and before the next append): the cut bytes go to
`audit-YYYY-MM-DD.jsonl.partial` for forensics and the chain continues from the last complete line. Audit records are not deleted with a user (accountability) and are not
part of a settings backup; retention is the only way they go. The same holds for the settings backups already taken (they
age out with `jllm.backup.keep`). State both in the privacy notice. The delete itself is recorded as `user.delete.data`,
with the outcome of each clean-up step, and the data export as `user.export`.

### Reading the trail

Administrators only, read-only:

| Call | Answer |
|---|---|
| `GET /api/admin/audit` | `{records, offset, limit, more}`, newest first |
| `GET /api/admin/audit/export?format=jsonl\|csv` | every matching record as a download (at most 1,000,000) |
| `GET /api/admin/audit/verify` | `{ok, checked, brokenAt, message, failures}` |

Filters (query parameters): `from`, `to` (an instant such as `2026-12-01T10:00:00Z`, or a day `2026-12-01`; `from`
inclusive, `to` exclusive, a day `to` includes that day), `actor` (exact), `action` (prefix: `auth.` gives every
sign-in event), `target` (exact), `offset`, `limit` (default 100, at most 1000). CSV values that start with `=`, `+`,
`-` or `@` get a leading `'` so a spreadsheet does not run them. With `jllm.audit.store=none` the calls answer 404.

### Outside jllm-web

```java
AuditStore store = new FileAuditStore(Path.of("audit"));
AuditPlugin audit = new AuditPlugin(store, AuditPlugin.Options.defaults());
builder.plugin(audit);
// at shutdown: audit.close(); store.close();
```

## Rules in configuration

Controls that auditors read belong in the settings file, not in code: `permissions.deny/ask/allow`, visibility lists
on MCP servers and REST APIs, `readOnly` sources, per-role tool patterns. Settings are layered (global, project,
explicit), and a rule that does not compile fails the load, naming the rule.

## Ports for your stores

| Port | Holds |
|---|---|
| `ChatSessionStore` | messages, mode, usage and title of each chat |
| `SubAgentRunLog` | sub-agent prompt, transcript, answer, status, usage |
| `StateStore` | per-chat grants and todo lists |
| `TokenStore` | OAuth tokens |
| `ToolApprovalPolicy` | approval decisions |

Defaults are in memory (library) or files (CLI, web). Implement the port to write to your database with your
retention and encryption. See [EXTENDING](../guides/extending.md).

## Flows

When the path matters more than the conversation, use [flows](../guides/workflow.md): the engine, not the model,
decides what runs next. Decisions and model replies are journaled and reused on resume, every flow is validated when
saved, and a person is asked at defined points. Not enforced yet: the `who` label of a question is shown only.
