package org.kendar.llm.harness.hooks;

public enum HookEvent {
    /** A user message arrived, before the model sees it. Can block it or add context. */
    USER_PROMPT,
    /** A tool is about to run, before the permission check. Can deny it, rewrite its input or add context. */
    PRE_TOOL,
    /** A tool finished. Can add context to its result. */
    POST_TOOL,
    /**
     * An agent (main or sub-agent, see {@link HookContext#agent()}) is about to finish with a final answer. Fires once
     * per completion attempt. A hook can veto the stop with {@link HookResult#continueWith}: the agent is told the
     * message and keeps working, up to {@code loop.verify.maxReentries} times. Not fired in plan mode or on cancel.
     */
    STOP,
    /** A model call is about to be made (main agent or sub-agent). Can deny it, which ends the run with an error. */
    PRE_LLM,
    /** A model call returned or failed. Observation only. */
    POST_LLM,
    /** An agent (the main one for a user turn, or a sub-agent) is about to start. Can deny it. */
    PRE_AGENT,
    /** An agent finished, successfully or not. Observation only. */
    POST_AGENT,
    /**
     * Raised by the host, outside any chat: the sign-in changed a user's role (identity provider group mapping).
     * {@link HookContext#input()} holds {@code user}, {@code from}, {@code to}, {@code group} (the matched group, or
     * null) and {@code reason}. Observation only: an audit trail.
     */
    ROLE_CHANGED,
    /**
     * Raised by the host, outside any chat: an administrator changed a security-relevant setting (sandbox scope, docker
     * host, images, policy, permissions), or a sandbox container changed state (start, stop, backup, remove, drop).
     * {@link HookContext#input()} holds {@code action}, {@code actor} (the administrator, or {@code system}),
     * {@code target} (the role, user or container), {@code detail} and, for an event of a chat (an approval),
     * {@code chatId}. Also raised for sign-in and sign-out ({@code auth.*}) and approvals ({@code approval.*}).
     * Observation only: an audit trail; the audit plugin ({@code jllm-audit}) keeps it in an {@code AuditStore}, other
     * hooks may forward it elsewhere.
     */
    AUDIT
}
