package org.kendar.llm.web.commons.legal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.identity.UserLifecycle;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.web.commons.Api;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.admin.AdminAudit;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Legal pages and acceptance (opt-in, {@code jllm.web.legal.enabled}). {@code GET /api/legal} is public (the pages and
 * the abuse contact, for the sign-in page and the footer); {@code GET /api/me/legal} says whether the signed-in user
 * must accept; {@code POST /api/me/legal/accept} records it: an AUDIT event {@code legal.accept} with the version and
 * the hash of the text, and the acceptance in the settings store (section {@value #SECTION}). While the text a user
 * accepted differs from the current one, {@link #required} is true and the gate answers 403 {@code legal_acceptance_required}
 * for everything but the paths of the accept screen. The record goes with the user on delete ({@link #forget}).
 */
public class LegalApi {

    /** The stored acceptances: {@code {userId: {version, hash, at}}}. */
    public static final String SECTION = "web.legalAcceptance";
    /** The error code of the gate. */
    public static final String REQUIRED = "legal_acceptance_required";
    /** Paths a user who has not accepted may still call. */
    public static final List<String> PATHS = List.of("/api/me", "/api/me/legal", "/api/me/legal/accept", "/api/logout");

    private final LegalPages pages;
    private final SettingsSink sink;
    private final Function<HookContext, HookResult> hooks;
    private final Clock clock;
    private final String abuseContact;

    public LegalApi(LegalPages pages, SettingsSink sink, Function<HookContext, HookResult> hooks, Clock clock, String abuseContact) {
        this.pages = pages;
        this.sink = sink;
        this.hooks = hooks;
        this.clock = clock;
        this.abuseContact = abuseContact == null || abuseContact.isBlank() ? null : abuseContact.strip();
    }

    public boolean enabled() {
        return pages.enabled();
    }

    /** Registers the removal of the acceptance record with the user delete. */
    public LegalApi register(UserLifecycle lifecycle) {
        lifecycle.register("legal-acceptance", this::forget);
        return this;
    }

    /** {@code GET /api/legal}: {@code {enabled, version, hash, pages: [{id, title, markdown}], abuseContact}}. */
    public Map<String, Object> view() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", pages.enabled());
        if (!pages.enabled()) return m;
        var s = pages.snapshot();
        m.put("version", s.version());
        m.put("hash", s.hash());
        m.put("pages", s.pages().stream().map(p -> Map.of("id", p.id(), "title", p.title(), "markdown", p.markdown())).toList());
        if (abuseContact != null) m.put("abuseContact", abuseContact);
        return m;
    }

    private JsonNode record(String userId) {
        if (sink == null) return null;
        return sink.get(SECTION).map(n -> n.get(userId)).orElse(null);
    }

    /** Whether the user must accept the current text before anything else. */
    public boolean required(Principal user) {
        if (!pages.enabled() || user == null) return false;
        JsonNode r = record(user.id());
        return r == null || !pages.snapshot().hash().equals(r.path("hash").asText());
    }

    /** {@code GET /api/me/legal}. */
    public Map<String, Object> status(Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", pages.enabled());
        if (!pages.enabled()) return m;
        var s = pages.snapshot();
        JsonNode r = record(user.id());
        m.put("required", required(user));
        m.put("version", s.version());
        m.put("hash", s.hash());
        m.put("acceptedVersion", r == null ? null : r.path("version").asText(null));
        m.put("acceptedAt", r == null ? null : r.path("at").asText(null));
        return m;
    }

    /** {@code POST /api/me/legal/accept} {@code {hash}}: the hash of the text on the screen; a stale one is refused (409). */
    public synchronized Map<String, Object> accept(Map<String, Object> body, Principal user) {
        if (user == null) throw new ApiException(401, "Sign in first");
        if (!pages.enabled()) throw new ApiException(404, "Legal pages are not enabled");
        if (sink == null) throw new ApiException(500, "Acceptance cannot be recorded: no settings store");
        var s = pages.snapshot();
        String hash = Api.text(body, "hash");
        if (!s.hash().equals(hash)) throw new ApiException(409, "The legal text changed; reload the page and read it again");
        ObjectNode all = sink.get(SECTION).filter(JsonNode::isObject).map(n -> (ObjectNode) n.deepCopy())
                .orElseGet(JsonNodeFactory.instance::objectNode);
        String at = clock.instant().toString();
        all.set(user.id(), JsonNodeFactory.instance.objectNode().put("version", s.version()).put("hash", s.hash()).put("at", at));
        sink.put(SECTION, all);
        AdminAudit.raise(hooks, user.id(), "legal.accept", user.id(), "version=" + s.version() + " hash=" + s.hash());
        return Map.of("accepted", true, "version", s.version(), "at", at);
    }

    /** Drops the record of a user (delete, expiry). */
    public synchronized void forget(String userId) {
        if (sink == null) return;
        sink.get(SECTION).filter(n -> n.isObject() && n.has(userId)).ifPresent(n -> {
            ObjectNode copy = n.deepCopy();
            copy.remove(userId);
            if (copy.isEmpty()) sink.remove(SECTION);
            else sink.put(SECTION, copy);
        });
    }
}
