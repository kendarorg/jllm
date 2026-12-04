package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.hooks.HookContext;

import java.util.function.Consumer;

/**
 * The audit trail of administrator changes (scope, docker hosts, images, policy, permissions, users): each is logged
 * and raised to the harness hooks as {@code AUDIT}, where the audit plugin keeps them in the audit store and other
 * hooks may forward them. Sign-in and sign-out ({@code auth.*}) take the same path through {@link #raise}. The
 * actor is the signed-in administrator of the request ({@link #actor}, set by the admin interceptor), {@code system}
 * for the expiry sweep and other work with no request.
 */
public final class AdminAudit {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger("jllm.audit");
    private static final ThreadLocal<String> ACTOR = new ThreadLocal<>();

    private AdminAudit() {
    }

    /** The administrator the current request runs for; null clears it (end of the request). */
    public static void actor(String id) {
        if (id == null) ACTOR.remove();
        else ACTOR.set(id);
    }

    /** The administrator of the current request, {@code system} when none. */
    public static String actor() {
        String a = ACTOR.get();
        return a == null ? "system" : a;
    }

    /**
     * Logs and raises one event; a failing hook never fails the change.
     *
     * @param action a dotted name: {@code role.save}, {@code docker-hosts.update}, {@code sandbox.drop}, ...
     * @param target the role, user or container it is about
     * @param detail what changed, short; never a secret
     */
    public static void emit(AgentHarness harness, String actor, String action, String target, String detail) {
        raise(harness == null ? null : harness::runHooks, actor, action, target, detail);
    }

    /**
     * As {@link #emit}, for a caller that holds the hook runner rather than the harness (sign-in).
     *
     * @param hooks where the event is raised; null = logged only
     */
    public static void raise(Consumer<HookContext> hooks, String actor, String action, String target, String detail) {
        log.info("AUDIT {} by {} on {}: {}", action, actor, target, detail);
        if (hooks == null) return;
        ObjectNode event = JsonNodeFactory.instance.objectNode();
        event.put("action", action);
        event.put("actor", actor);
        event.put("target", target);
        event.put("detail", detail);
        try {
            hooks.accept(HookContext.audit(event, actor + " " + action + " " + target));
        } catch (RuntimeException e) { // boundary: an audit hook never breaks the change
            log.warn("Audit hook failed: {}", e.toString());
        }
    }
}
