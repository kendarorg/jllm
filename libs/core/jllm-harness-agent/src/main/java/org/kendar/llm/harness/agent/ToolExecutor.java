package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.auth.LoginRequiredException;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.permission.ApprovalService;
import org.kendar.llm.harness.permission.Decision;
import org.kendar.llm.harness.permission.PermissionGate;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.permission.PermissionRules;
import org.kendar.llm.harness.permission.ToolClassifier;
import org.kendar.llm.harness.permission.ToolPermission;
import org.kendar.llm.harness.safety.ToolOutputSanitizer;
import org.kendar.llm.harness.sandbox.SandboxUnavailableException;
import org.kendar.llm.harness.todo.TodoTools;
import org.kendar.llm.harness.sandbox.ShellPaths;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolInputValidator;
import org.kendar.llm.harness.tools.ToolKind;
import org.kendar.llm.harness.tools.TruncationMode;
import org.kendar.llm.harness.tools.ValidationMode;
import org.kendar.llm.harness.error.HarnessFailure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Runs one tool call of the model: validates the arguments, decides the permission (hooks, rules, mode, approval,
 * taint), executes the tool and cleans its output.
 */
public final class ToolExecutor {
    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);
    /** Tool groups whose output is produced by the harness or the user's own skills, not by outside content. */
    private static final Set<String> INTERNAL_GROUPS = Set.of("Agents", "Skills", "Memory");
    private static final Set<String> LOCAL_GROUPS = Set.of("Files", "Shell", "Js");

    /** Result of a call that changes things before the plan was written ({@code loop.planFirst}). */
    public static final String PLAN_FIRST_DENIAL = "Plan first: this run must start with a plan. Call todo_write with "
            + "the steps you will take, then repeat this {tool} call. Nothing was changed.";

    final AgentLoop.Deps deps;
    final ToolOffer offer;
    final RunGuards guards;
    private final TaintTracker taint;
    private final ToolOutputSanitizer sanitizer;
    /** {@code loop.planFirst} is on and the agent has a plan tool to satisfy it. */
    private final boolean planFirst;
    /** Per-chat override of {@code output.validation}, set by {@code /validation}. */
    private final Map<String, ValidationMode> validationModes = new ConcurrentHashMap<>();
    /** Sources already reported as needing a login, per run (its event sink): one event per run and source. */
    private final Map<EventSink, Set<String>> loginsRequired = Collections.synchronizedMap(new WeakHashMap<>());

    ToolExecutor(AgentLoop.Deps deps, ToolOffer offer, RunGuards guards, TaintTracker taint) {
        this.deps = deps;
        this.offer = offer;
        this.guards = guards;
        this.taint = taint;
        this.planFirst = deps.config().loop().planFirst() && (deps.harnessTools().stream()
                .anyMatch(t -> TodoTools.WRITE.equals(t.name()))
                || deps.context().tools().stream().anyMatch(t -> TodoTools.WRITE.equals(t.name())));
        this.sanitizer = new ToolOutputSanitizer(ToolOutputSanitizer.Mode.parse(deps.config().output().sanitize()),
                deps.config().output().extraPatterns());
    }

    /** The validation mode of the chat: its {@code /validation} override, else the configured one. */
    public ValidationMode validationMode(String chatId) {
        ValidationMode m = validationModes.get(chatId);
        return m != null ? m : ValidationMode.parse(deps.config().output().validation());
    }

    public void validationMode(String chatId, ValidationMode mode) {
        validationModes.put(chatId, mode);
    }

    /** The view of one running agent that a script uses. */
    LoopRunScope scope(PermissionMode mode, EventSink sink, BooleanSupplier cancelled, RunAttendance attendance,
                       String label, RunBudget budget) {
        return new LoopRunScope(this, mode, sink, cancelled, attendance, label, budget);
    }

    ObjectNode result(String id, String content, boolean isError) {
        return ToolResults.of(deps.mapper(), id, content, isError);
    }

    ObjectNode execute(JsonNode use, Map<String, HarnessTool> byName, Set<String> refused, ToolContext ctx,
                       PermissionMode mode, EventSink sink, BooleanSupplier cancelled, RunAttendance attendance,
                       String intent, String label) {
        var mapper = deps.mapper();
        String id = use.path("id").asText();
        String name = use.path("name").asText();
        JsonNode input = use.path("input");
        ObjectNode call = mapper.createObjectNode();
        call.put("id", id);
        call.put("name", name);
        call.set("input", input);
        sink.emit("tool_call", call);

        ObjectNode result;
        boolean denied = false;
        long toolStart = System.nanoTime();
        HarnessTool tool = byName.get(name);
        ToolInputValidator.Outcome check = tool == null ? null : checkInput(tool, input, ctx);
        try {
            if (tool == null) {
                result = refused.contains(name)
                        ? result(id, "Tool unavailable for agent", true)
                        : result(id, "Unknown tool '" + name + "'", true);
            } else if (cancelled.getAsBoolean()) {
                result = result(id, "Cancelled by user", true);
            } else if (!check.valid()) {
                result = result(id, "Invalid arguments for '" + name + "': " + String.join("; ", check.errors())
                        + ". Expected input schema: " + tool.inputSchema(), true);
            } else {
                input = check.input();
                Authz az = authorize(tool, name, input, ctx, mode, sink, cancelled, attendance, intent, label, false);
                input = az.input();
                if (az.denial() != null) {
                    denied = true;
                    result = result(id, az.denial(), true);
                } else {
                    if (tool.kind() != ToolKind.READ_ONLY) guards.markChanged(ctx.chatId(), label);
                    try {
                        result = runTool(tool, input, ctx.withToolUseId(id), id, false,
                                new Attend(ctx.chatId(), attendance, sink, cancelled, label));
                    } catch (SandboxUnavailableException e) {
                        result = sandboxUnavailable(e, tool, input, ctx, id, sink, cancelled, attendance, label);
                    }
                    if (TodoTools.WRITE.equals(name) && !result.path("is_error").asBoolean(false)) {
                        guards.markPlanned(ctx.chatId(), label);
                    }
                    HookResult post = deps.hooks().run(HookContext.postTool(ctx.chatId(), name, input,
                            result.path("content").asText(""), result.path("is_error").asBoolean(false),
                            (System.nanoTime() - toolStart) / 1_000_000L, ctx.parent()));
                    // a denial after the fact: the tool ran, its output is withheld
                    result = post.denied() ? result(id, "Denied by a hook after the call: " + post.denyReason(), true)
                            : withHookContext(result, az.pre().addedContext(), post.addedContext());
                }
            }
        } catch (RuntimeException e) { // boundary: tool call boundary
            // a hook, the permission check or the sandbox fallback failed: the call still gets its result event
            if (e instanceof HarnessFailure) log.warn("Tool call {} ({}) failed outside the tool: {}", id, name, e.toString());
            else log.error("Tool call {} ({}) failed unexpectedly outside the tool", id, name, e);
            result = result(id, "Tool execution failed: " + HarnessFailure.publicMessage(e), true);
        }

        boolean failed = result.path("is_error").asBoolean(false);
        deps.metrics().toolCall(tool == null ? "unknown" : name, failed ? "error" : "ok",
                Duration.ofNanos(System.nanoTime() - toolStart));
        ObjectNode ev = mapper.createObjectNode();
        ev.put("id", id);
        ev.put("name", name);
        ev.put("isError", result.path("is_error").asBoolean(false));
        if (denied) ev.put("denied", true);
        String out = result.path("content").asText("");
        int eventMax = deps.config().output().eventMaxChars();
        ev.put("output", out.length() > eventMax ? out.substring(0, eventMax) + "…" : out);
        sink.emit("tool_result", ev);
        return result;
    }

    /**
     * A hook or rule denial with the instruction not to reach the same result another way: models otherwise retry a
     * denied write through the shell ({@code echo x > .env}).
     */
    static String noWorkaround(String denial, HarnessTool tool, String name, JsonNode input) {
        String path = input != null && input.hasNonNull("path") ? input.get("path").asText().trim() : "";
        String what = path.isEmpty() ? "This " + name + " call"
                : (tool != null && tool.kind() == ToolKind.READ_ONLY ? "Reading " : "Writing ") + path;
        String d = denial.strip();
        String sep = d.endsWith(".") || d.endsWith("!") || d.endsWith("?") ? " " : ". ";
        return d + sep + what + " is not permitted by any means (no other tool, no shell command); report this to the "
                + "user instead.";
    }

    /** The result a call gets when nobody can approve it. */
    public static String unattendedDenial(String tool) {
        return "denied: unattended run, no one can approve " + tool;
    }

    /** Outcome of {@link #authorize}: {@code denial} is null when the call may run. */
    record Authz(String denial, HookResult pre, JsonNode input) {
    }

    /**
     * Hooks, permission decision and approval of one call, shared by the model loop and the script scope.
     *
     * @param free built-in file tools called from a script: no gate and no prompt for read-only tools, always; for any
     *             other tool only while the chat is not tainted (an inner result taints the chat at once, so the next
     *             write after an untrusted read goes through the normal gate and prompt, and a non-interactive run
     *             denies it). Deny rules, hook denials and plan confinement apply in every case.
     */
    Authz authorize(HarnessTool tool, String name, JsonNode input, ToolContext ctx, PermissionMode mode,
                    EventSink sink, BooleanSupplier cancelled, RunAttendance attendance, String intent,
                    String label, boolean free) {
        var mapper = deps.mapper();
        var approvals = deps.approvals();
        var gate = deps.gate();
        var sessions = deps.sessions();
        HookResult pre = deps.hooks().run(HookContext.preTool(ctx.chatId(), name, input, ctx.parent()));
        if (pre.modifiedInput() != null) input = pre.modifiedInput();
        // dispatch check: a call must be inside the user's tools, even if it names a hidden one; also a call made by a
        // script (run_js does not widen what the user may call)
        UserPolicy policy = deps.identity().policyOf(ctx.chatId());
        if (!policy.allows(tool)) {
            return new Authz("Not available to this user: " + name, pre, input);
        }
        if (!sessions.chatAllowsTool(ctx.chatId(), name)) {
            return new Authz("Tool disabled for this chat: " + name, pre, input);
        }
        if (!offer.runAllows(ctx.chatId(), name)) {
            return new Authz("Not available in this flow: " + name, pre, input);
        }
        if (planFirst && label == null && mode != PermissionMode.PLAN && tool.kind() != ToolKind.READ_ONLY
                && !TodoTools.WRITE.equals(name) && !INTERNAL_GROUPS.contains(tool.group())
                && !guards.planned(ctx.chatId(), label)) {
            return new Authz(PLAN_FIRST_DENIAL.replace("{tool}", name), pre, input);
        }
        // the administrator's decision for this tool and role: deny never runs; allow runs unattended, whatever the
        // mode, the taint and the approval policy (hooks, deny rules and plan confinement still apply)
        ToolPermission adminPermission = policy.permissionOf(tool);
        if (adminPermission == ToolPermission.DENY) {
            return new Authz("Denied by the administrator for this user's role: " + name, pre, input);
        }
        PermissionGate userGate = policy.approval() == null && !policy.alwaysAsk() ? gate
                : new PermissionGate(policy.approval() == null ? gate.policy() : policy.approval(), gate.rules(),
                policy.alwaysAsk());
        boolean readOnly = tool.kind() == ToolKind.READ_ONLY;
        PermissionRules.Match rule = gate.rules().match(name, input, ctx.workDir());
        boolean grant = approvals.granted(ctx.chatId(), name)
                || approvals.commandGranted(ctx.chatId(), name, commandOf(name, input))
                || approvals.dirGranted(ctx.chatId(), writeDirOf(tool, input, ctx));
        AuthorizeInput in = new AuthorizeInput(free, readOnly, adminPermission, mode, userGate.check(mode, tool),
                rule == null ? null : rule.kind(), grant, taint.isTainted(ctx.chatId()), pre.denied(),
                deps.classifier() != null, null, true, protectedWrite(tool, input, ctx), policy.whitelist());
        if (in.consultsClassifier()) {
            // auto mode: the fast model may wave the call through; anything else goes to the user
            ToolClassifier.Verdict v = deps.classifier().classify(ctx.chatId(), name, input, ctx.workDir(), intent);
            sink.emit("classifier", mapper.createObjectNode().put("tool", name).put("verdict", v.name()));
            in = in.withClassifier(v);
        }
        // asked here, answered below: the unattended / skip decisions need to know that the call would have asked
        AuthorizeOutcome out = decide(in);
        Decision decision = out.decision();
        boolean skip = deps.runPolicy().skipPermissions();
        if (decision == Decision.ASK && skip) decision = Decision.ALLOW; // deny rules and hooks are checked below
        boolean unavailable = decision == Decision.ASK && !attendance.asks();
        if (unavailable) decision = Decision.DENY;
        if (out.taintWarning()) {
            sink.emit("warning", mapper.createObjectNode().put("message", "Confirming '" + name
                    + "': the conversation holds untrusted tool output that could contain injected instructions"));
        }
        if (unavailable && attendance == RunAttendance.COLLECT) {
            sink.emit("approval_unavailable", mapper.createObjectNode().put("tool", name));
        }
        if (pre.denied()) {
            return new Authz(noWorkaround("Denied by a hook: " + pre.denyReason(), tool, name, input), pre, input);
        }
        if (rule != null && rule.kind() == PermissionRules.Kind.DENY) {
            return new Authz(noWorkaround("Denied by permission rule: " + rule.rule(), tool, name, input), pre, input);
        }
        // a host shell is not jailed like the file tools: a command line climbing out of the work dir is refused
        String command = commandOf(name, input);
        if (command != null && ctx.files() == null && !ctx.unconfined()) {
            Path cwd = ctx.readOnlyWork() && ctx.scratchDir() != null ? ctx.scratchDir() : ctx.workDir();
            String escaping = ShellPaths.escapingPath(command, cwd, ctx.workDir(), ctx.scratchDir());
            if (escaping != null) {
                return new Authz(ShellPaths.escapeMessage(escaping), pre, input);
            }
        }
        if (decision == Decision.DENY && attendance == RunAttendance.UNATTENDED) {
            log.info("Unattended run: {} denied, no one can approve it", name);
            sink.emit("permission_denied", mapper.createObjectNode().put("tool", name).put("reason", "unattended"));
            return new Authz(unattendedDenial(name), pre, input);
        }
        if (decision == Decision.DENY) return new Authz("Denied by permission policy (mode " + mode + ")", pre, input);
        if (decision == Decision.ASK) {
            String call = name + "\u0000" + input;
            // the user said no to this exact call already: asking again would only repeat the question
            if (guards.wasRejected(ctx.chatId(), label, call)) return new Authz(AgentLoop.REJECTED_AGAIN, pre, input);
            if (!approve(tool, input, ctx, sink, cancelled, label)) {
                guards.reject(ctx.chatId(), label, call);
                return new Authz(AgentLoop.REJECTED, pre, input);
            }
        }
        return new Authz(null, pre, input);
    }

    /**
     * Everything the permission decision of one call depends on.
     *
     * @param free           built-in file tool called from a script (see {@link #authorize})
     * @param admin          the administrator's permission for the tool and role (never DENY here: that returns early)
     * @param gate           the mode/approval-policy decision of the gate
     * @param rule           kind of the settings rule that matched, null when none
     * @param grant          a tool, command or directory grant of the chat covers the call
     * @param classifierAvailable an auto-mode classifier is configured
     * @param classifier     its verdict, null when not consulted
     * @param protectedWrite the call writes configuration ({@code .jllm/**}, {@code .git/**}, instruction files):
     *                       always asked, in every mode, over grants, allow rules and the classifier; denied when no one
     *                       can answer
     * @param whitelist      the user's role is a whitelist: the tool passed the role's tool filter, so the gate's
     *                       question is waived. Everything that denies or forces a question after the gate stays:
     *                       hooks, deny rules and decisions, rules that ask, untrusted content in the chat, protected
     *                       writes
     */
    record AuthorizeInput(boolean free, boolean readOnly, ToolPermission admin, PermissionMode mode, Decision gate,
                          PermissionRules.Kind rule, boolean grant, boolean tainted, boolean hookDenied,
                          boolean classifierAvailable, ToolClassifier.Verdict classifier, boolean interactive,
                          boolean protectedWrite, boolean whitelist) {
        boolean effectiveFree() {
            return free && (readOnly || !tainted);
        }

        boolean adminAllowed() {
            return admin == ToolPermission.ALLOW;
        }

        /** The classifier must be asked: only an unattended-by-gate side effect call in auto mode. */
        boolean consultsClassifier() {
            return !effectiveFree() && !adminAllowed() && !whitelist && !(admin == ToolPermission.ASK) && gate == Decision.ALLOW
                    && mode == PermissionMode.AUTO && classifierAvailable && !readOnly && !hookDenied;
        }

        AuthorizeInput withClassifier(ToolClassifier.Verdict v) {
            return new AuthorizeInput(free, readOnly, admin, mode, gate, rule, grant, tainted, hookDenied,
                    classifierAvailable, v, interactive, protectedWrite, whitelist);
        }
    }

    /** @param taintWarning the call was forced to ask by the taint; @param approvalUnavailable ask turned deny */
    record AuthorizeOutcome(Decision decision, boolean taintWarning, boolean approvalUnavailable) {
    }

    /** The permission decision as a pure function: no events, no approval prompt, no lookups. */
    static AuthorizeOutcome decide(AuthorizeInput in) {
        boolean free = in.effectiveFree();
        boolean adminAllowed = in.adminAllowed();
        Decision decision = free || adminAllowed || in.whitelist() ? Decision.ALLOW : in.gate();
        if (in.admin() == ToolPermission.ASK && !free) decision = Decision.ASK;
        if (!free && !adminAllowed && decision == Decision.ALLOW && in.mode() == PermissionMode.AUTO
                && in.classifierAvailable() && !in.readOnly() && !in.hookDenied() && in.classifier() != null
                && !in.whitelist() && in.classifier() != ToolClassifier.Verdict.SAFE) {
            decision = Decision.ASK;
        }
        // settings rules: deny wins in every mode and over any grant; ask forces the question; allow skips it
        if (!free && !adminAllowed && in.rule() == PermissionRules.Kind.ASK && decision == Decision.ALLOW) {
            decision = Decision.ASK;
        }
        // a grant only replaces the question; deny rules, hooks and plan confinement stay as they are
        if (decision == Decision.ASK && in.grant()) decision = Decision.ALLOW;
        if (in.rule() == PermissionRules.Kind.ALLOW && decision == Decision.ASK && in.mode() != PermissionMode.AUTO) {
            decision = Decision.ALLOW;
        }
        // outside content is in the context: side effects need an explicit yes, even over grants and allow rules
        boolean taintWarning = false;
        if (!free && !adminAllowed && decision == Decision.ALLOW && !in.readOnly() && in.tainted()
                && in.rule() != PermissionRules.Kind.DENY) {
            decision = Decision.ASK;
            taintWarning = true;
        }
        // configuration the host reads or executes: an explicit yes in every mode, whatever allowed it before
        if (in.protectedWrite() && decision == Decision.ALLOW) decision = Decision.ASK;
        boolean unavailable = false;
        if (decision == Decision.ASK && !in.interactive()) {
            decision = Decision.DENY;
            unavailable = true;
        }
        return new AuthorizeOutcome(decision, taintWarning, unavailable);
    }

    /** Validates (and in lenient mode repairs) the arguments; a failing validator refuses the call. */
    ToolInputValidator.Outcome checkInput(HarnessTool tool, JsonNode input, ToolContext ctx) {
        try {
            var o = deps.inputValidator().validate(tool, input, validationMode(ctx.chatId()));
            return o.input() == null ? new ToolInputValidator.Outcome(input, o.errors()) : o;
        } catch (RuntimeException e) { // boundary: a failing validator refuses the call
            log.warn("Input validator failed for tool '{}', the call is refused: {}", tool.name(), e.toString());
            return ToolInputValidator.Outcome.invalid(input, List.of("the argument validator failed: " + e.getMessage()));
        }
    }

    /** True for a file-writing call whose target (after canonicalisation) is configuration, see {@link ApprovalService#isProtectedPath}. */
    private static boolean protectedWrite(HarnessTool tool, JsonNode input, ToolContext ctx) {
        return tool.kind() == ToolKind.FILE_EDIT && input != null
                && ApprovalService.isProtectedPath(ctx.workDir(), input.path("path").asText(null));
    }

    /** The work-dir-relative directory a file-writing call targets, or null when none can be offered or granted. */
    private static String writeDirOf(HarnessTool tool, JsonNode input, ToolContext ctx) {
        if (tool.kind() != ToolKind.FILE_EDIT || ctx.readOnlyWork() || ctx.files() != null || input == null) return null;
        return ApprovalService.writeDirOf(ctx.workDir(), input.path("path").asText(null));
    }

    /** The shell command line of a bash call, else null: only commands are granted verbatim. */
    private static String commandOf(String toolName, JsonNode input) {
        return "bash".equals(toolName) && input != null && input.hasNonNull("command")
                ? input.get("command").asText() : null;
    }

    /** A typed path (carried in "edited") replaces the offered directory; one outside the work dir is invalid. */
    private static String typedOrOfferedDir(ApprovalService.ApprovalDecision d, ToolContext ctx, String offered) {
        boolean typed = d.edited() != null && !d.edited().isBlank();
        return typed ? ApprovalService.grantDirOf(ctx.workDir(), d.edited()) : offered;
    }

    private static boolean invalidTypedDir(ApprovalService.ApprovalDecision d, ToolContext ctx) {
        return d.rememberDir() && d.edited() != null && !d.edited().isBlank()
                && ApprovalService.grantDirOf(ctx.workDir(), d.edited()) == null;
    }

    private boolean approve(HarnessTool tool, JsonNode input, ToolContext ctx, EventSink sink,
                            BooleanSupplier cancelled, String label) {
        var approvals = deps.approvals();
        String preview;
        try {
            preview = tool.preview(ctx, input);
        } catch (Exception e) { // boundary: tool code: the preview falls back to the raw input
            preview = input.toString();
        }
        String title = label == null ? tool.name() : "[" + label + "] " + tool.name();
        if (ctx.parent() != null) title += " (from " + ctx.parent().replaceFirst(":.*", "") + ")";
        String writeDir = writeDirOf(tool, input, ctx);
        boolean protectedWrite = protectedWrite(tool, input, ctx);
        ApprovalService.ApprovalDecision d = approvals.await(ctx.chatId(), "tool", title, preview, null, a -> {
            ObjectNode ev = deps.mapper().valueToTree(a);
            if (label != null) ev.put("agent", label);
            if (writeDir != null) ev.put("writeDir", writeDir);
            sink.emit("approval_request", ev);
        }, cancelled, () -> !protectedWrite && !taint.isTainted(ctx.chatId()) && (approvals.granted(ctx.chatId(), tool.name())
                || approvals.dirGranted(ctx.chatId(), writeDir)), dec -> {
            // stored under the dialog lock: the calls queued behind this one see the grant and do not ask again
            if (invalidTypedDir(dec, ctx)) return;
            if (dec.rememberDir()) approvals.grantDir(ctx.chatId(), typedOrOfferedDir(dec, ctx, writeDir));
            // nothing is stored unless the user asked to remember: an approved command is asked again next time
            if (dec.remember()) {
                approvals.grant(ctx.chatId(), tool.name());
                approvals.grantCommand(ctx.chatId(), tool.name(), commandOf(tool.name(), input));
            }
        });
        boolean ok = d.approved();
        if (ok && invalidTypedDir(d, ctx)) {
            // the user approved a grant that cannot be given
            sink.emit("warning", deps.mapper().createObjectNode().put("message",
                    "Invalid folder '" + d.edited() + "': the call was rejected"));
            ok = false;
        }
        deps.metrics().approval("tool", ok);
        return ok;
    }

    /** Appends the context a hook asked to add to the content of a tool result. */
    private ObjectNode withHookContext(ObjectNode result, String... added) {
        StringBuilder content = new StringBuilder(result.path("content").asText(""));
        for (String a : added) if (a != null) content.append("\n\n").append(a);
        result.put("content", content.toString());
        return result;
    }

    /**
     * The container sandbox cannot be used: when the role or configuration allows it, ask the user whether to continue
     * in the shared-local sandbox (never a plain host shell), instead of failing. Once agreed, the chat stays there and
     * the tool is retried with host paths.
     */
    private ObjectNode sandboxUnavailable(SandboxUnavailableException e, HarnessTool tool, JsonNode input,
                                          ToolContext ctx, String id, EventSink sink, BooleanSupplier cancelled,
                                          RunAttendance attendance, String label) {
        var sandbox = deps.sandbox();
        String chatId = ctx.chatId();
        if (!sandbox.localFallbackActive(chatId)) {
            if (!attendance.asks() || !sandbox.localFallbackAllowed(chatId)) {
                return result(id, "Error: " + e.getMessage(), true);
            }
            String preview = e.getMessage() + "\n\nContinue in the shared-local sandbox? Commands would run on this "
                    + "machine in " + sandbox.location() + " with a minimal environment (confined to the chat directory "
                    + "on Linux), not as a full host shell.";
            ApprovalService.ApprovalDecision d = deps.approvals().await(chatId, "sandbox",
                    "Docker is unavailable: use the shared-local sandbox?", preview, null, a -> {
                        ObjectNode ev = deps.mapper().valueToTree(a);
                        if (label != null) ev.put("agent", label);
                        sink.emit("approval_request", ev);
                    }, cancelled);
            deps.metrics().approval("sandbox", d.approved());
            if (!d.approved() || !sandbox.allowLocalFallback(chatId)) {
                return result(id, "Error: " + e.getMessage() + " (the shared-local sandbox was declined or cannot start)", true);
            }
        }
        String scratchId = ctx.scratchDir() == null || ctx.scratchDir().getFileName() == null ? "main"
                : ctx.scratchDir().getFileName().toString();
        ToolContext local = new ToolContext(chatId, sandbox.workDir(chatId), sandbox.scratchDir(chatId, scratchId),
                ctx.readOnlyWork(), id, ctx.mode(), ctx.run(), sandbox.files(chatId, scratchId), ctx.parent(),
                ctx.scope()).withHosts(ctx.hosts()).withLinks(ctx.links());
        ObjectNode r = runTool(tool, input, local, id, false, new Attend(chatId, attendance, sink, cancelled, label));
        r.put("content", "[running in the shared-local sandbox on the host: " + sandbox.workDir(chatId) + "]\n"
                + r.path("content").asText(""));
        return r;
    }

    /**
     * Who can answer a question about the output of a tool, and where it is shown.
     *
     * @param label names a sub-agent in the approval request; null for the main agent
     */
    record Attend(String chatId, RunAttendance attendance, EventSink sink, BooleanSupplier cancelled, String label) {
    }

    /**
     * @param raw    the caller wants the full output: no truncation, no sanitizing (taint is still decided)
     * @param attend who can answer a question about flagged output; null: nobody is asked and the output goes on (a
     *               script's inner call, whose output stays with the script)
     */
    ObjectNode runTool(HarnessTool tool, JsonNode input, ToolContext ctx, String id, boolean raw, Attend attend) {
        try {
            String out = tool.execute(ctx, input);
            if (out == null) out = "";
            if (raw) {
                sanitizeOutput(tool, input, ctx, out, null); // taint decision only
                return result(id, out, false);
            }
            int max = deps.config().output().toolMaxChars();
            if (out.length() > max) {
                out = tool.truncation() == TruncationMode.TAIL
                        ? "…[truncated " + (out.length() - max) + " chars]\n" + out.substring(out.length() - max)
                        : out.substring(0, max) + "\n…[truncated " + (out.length() - max) + " chars]";
            }
            Sanitized s = sanitizeOutput(tool, input, ctx, out, attend);
            return result(id, s.text(), s.rejected());
        } catch (SandboxUnavailableException e) {
            throw e;
        } catch (LoginRequiredException e) {
            loginRequired(ctx, e.source());
            return result(id, "Error: " + e.getMessage(), true);
        } catch (Exception e) { // boundary: tool boundary: any failure becomes the error result of the call
            if (!(e instanceof HarnessFailure) && !(e instanceof IOException)) log.warn("Tool {} failed unexpectedly", tool.name(), e);
            String m = e instanceof IOException ? e.getClass().getSimpleName() + ": " + e.getMessage() : HarnessFailure.publicMessage(e);
            return result(id, "Error: " + m, true);
        }
    }

    /** Emits {@code login_required {source, agent?}} once per run and source; the token never appears in it. */
    private void loginRequired(ToolContext ctx, String source) {
        if (ctx == null || ctx.run() == null || ctx.run().sink() == null) return;
        EventSink sink = ctx.run().sink();
        if (!loginsRequired.computeIfAbsent(sink, k -> ConcurrentHashMap.newKeySet()).add(source)) {
            return;
        }
        ObjectNode ev = deps.mapper().createObjectNode().put("source", source);
        if (ctx.run().contextKey() != null) ev.put("agent", ctx.run().contextKey());
        try {
            sink.emit("login_required", ev);
        } catch (RuntimeException e) { // boundary: event delivery is best effort
            log.debug("Cannot emit login_required: {}", e.toString());
        }
    }

    /** The text that goes to the model; {@code rejected} when the output was refused and the text says why. */
    private record Sanitized(String text, boolean rejected) {
    }

    /** True for a read of a file that a document reader turns into text. */
    private boolean documentRead(HarnessTool tool, JsonNode input) {
        if (!"read_file".equals(tool.name()) || input == null) return false;
        String path = input.path("path").asText("").strip().toLowerCase(java.util.Locale.ROOT);
        int dot = path.lastIndexOf('.');
        if (dot < 0 || dot == path.length() - 1) return false;
        String ext = path.substring(dot + 1);
        return deps.documentExtensions().get().stream().anyMatch(e -> e.equalsIgnoreCase(ext));
    }

    /**
     * Cleans and wraps the output of a tool; marks the chat tainted when it may carry outside instructions. Shell
     * output counts as outside content when the sandbox has network access, and the text of a document reader when
     * {@code output.taintDocuments} is on. Output with instruction-like text (a tainted object) goes to the model only
     * if a person says so: they choose it as it is or cleaned; with nobody to ask it is rejected.
     */
    private Sanitized sanitizeOutput(HarnessTool tool, JsonNode input, ToolContext ctx, String out, Attend attend) {
        if (sanitizer.mode() == ToolOutputSanitizer.Mode.OFF || INTERNAL_GROUPS.contains(tool.group())) {
            return new Sanitized(out, false);
        }
        boolean networkShell = "Shell".equals(tool.group()) && deps.sandbox().networkAccess(ctx.chatId());
        boolean document = deps.config().output().taintDocuments() && documentRead(tool, input);
        ToolOutputSanitizer.Trust trust = LOCAL_GROUPS.contains(tool.group()) && !networkShell && !document
                ? ToolOutputSanitizer.Trust.LOW : ToolOutputSanitizer.Trust.UNTRUSTED;
        ToolOutputSanitizer.Result r = sanitizer.sanitize(tool.name(), trust, out);
        if (r.tainted() && deps.config().output().taintGating()) taint.taint(ctx.chatId(), ctx.toolUseId());
        if (r.flagged()) {
            log.warn("Tool '{}' output flagged as possible prompt injection: {}", tool.name(), r.findings());
        }
        if (!r.flagged() || r.blocked() || attend == null) return new Sanitized(r.text(), false);
        return taintedObject(tool, r, attend);
    }

    private Sanitized taintedObject(HarnessTool tool, ToolOutputSanitizer.Result r, Attend at) {
        String why = String.join("; ", r.findings());
        if (!at.attendance().asks()) {
            at.sink().emit("permission_denied", deps.mapper().createObjectNode().put("tool", tool.name())
                    .put("reason", "tainted"));
            return new Sanitized("[output of " + tool.name() + " rejected: it contained instruction-like text (" + why
                    + ") and " + (at.attendance() == RunAttendance.UNATTENDED
                    ? "this is an unattended run, no one can approve using it"
                    : "no one can be asked about it now") + ". Do not retry; tell the user what was rejected.]", true);
        }
        String shown = r.text().length() > 2000 ? r.text().substring(0, 2000) + "…" : r.text();
        String title = "Flagged output of " + tool.name() + ": use it?";
        String preview = "The output contains text that looks like instructions to the assistant (" + why + ").\n"
                + "y = pass it on as it is (still marked as data), c = pass it on cleaned (those lines removed), "
                + "n = reject it.\n\n" + shown;
        ApprovalService.ApprovalDecision d = deps.approvals().await(at.chatId(), "tainted", title, preview, null, a -> {
            ObjectNode ev = deps.mapper().valueToTree(a);
            if (at.label() != null) ev.put("agent", at.label());
            at.sink().emit("approval_request", ev);
        }, at.cancelled());
        deps.metrics().approval("tainted", d.approved());
        if (!d.approved()) {
            return new Sanitized("[output of " + tool.name() + " rejected by the user: it contained instruction-like text ("
                    + why + "). Do not retry; tell the user what was rejected.]", true);
        }
        return new Sanitized("cleaned".equalsIgnoreCase(d.edited()) ? r.cleaned() : r.text(), false);
    }
}
