package org.kendar.llm.web.spring;

import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.admin.AbuseControlApi;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The fast response tools of an administrator ({@link AbuseControlApi}): the runs kill switch, disable and enable of a
 * user, the list of active users. The admin gate has already run for {@code /api/admin/**}.
 */
@RestController
public class AbuseControlController {

    private final AbuseControlApi api;

    public AbuseControlController(AbuseControlApi api) {
        this.api = api;
    }

    @GetMapping("/api/admin/runs")
    public Map<String, Object> runs() {
        return api.runs();
    }

    @PutMapping("/api/admin/runs")
    public Map<String, Object> setRuns(@RequestBody Map<String, Object> body) {
        return api.setRuns(body);
    }

    @PostMapping("/api/admin/users/{id}/disable")
    public Map<String, Object> disable(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body,
                                       @RequestAttribute(value = Principal.ATTR, required = false) Principal me) {
        return api.disableUser(id, body, me);
    }

    @PostMapping("/api/admin/users/{id}/enable")
    public Map<String, Object> enable(@PathVariable String id) {
        return api.enableUser(id);
    }

    @GetMapping("/api/admin/active-users")
    public Map<String, Object> activeUsers(@RequestParam(value = "limit", required = false) Integer limit) {
        return api.activeUsers(limit);
    }
}
