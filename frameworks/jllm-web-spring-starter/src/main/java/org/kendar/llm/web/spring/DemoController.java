package org.kendar.llm.web.spring;

import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.admin.AdminAudit;
import org.kendar.llm.web.commons.admin.DemoContent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Demo content ({@link DemoContent}): the admin install, and the getting-started chat of the caller. */
@RestController
public class DemoController {

    private final DemoContent demo;
    private final org.kendar.llm.harness.AgentHarness harness;

    public DemoController(DemoContent demo, org.kendar.llm.harness.AgentHarness harness) {
        this.demo = demo;
        this.harness = harness;
    }

    /** {@code POST /api/admin/demo/install} {@code {roles: [..]}}: roles the demo flow is shared with (default everybody). Audited. */
    @PostMapping("/api/admin/demo/install")
    public Map<String, Object> install(@RequestBody(required = false) Map<String, Object> body) {
        List<String> roles = new java.util.ArrayList<>();
        if (body != null && body.get("roles") instanceof List<?> l) l.forEach(r -> roles.add(String.valueOf(r)));
        Map<String, Object> out = demo.install(roles);
        AdminAudit.emit(harness, AdminAudit.actor(), "demo.install", "demo", out.toString());
        return out;
    }

    /** {@code POST /api/me/getting-started}: the caller's getting-started chat (created once). */
    @PostMapping("/api/me/getting-started")
    public Map<String, Object> gettingStarted(@RequestAttribute(value = Principal.ATTR, required = false) Principal me) {
        if (me == null) throw new ApiException(401, "Sign in first");
        return Map.of("chatId", demo.seedChat(me.id()));
    }
}
