package org.kendar.llm.web.spring;

import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.admin.SpendApi;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Spend against budgets: {@code /api/me/usage} for the signed-in user, {@code /api/admin/spend} and the spend reset for
 * administrators (the admin gate has run for those paths).
 */
@RestController
public class SpendController {

    private final SpendApi spend;

    public SpendController(SpendApi spend) {
        this.spend = spend;
    }

    @GetMapping("/api/me/usage")
    public Map<String, Object> usage(@RequestAttribute(value = Principal.ATTR, required = false) Principal principal) {
        return spend.usage(principal);
    }

    @GetMapping("/api/admin/spend")
    public Map<String, Object> table(@RequestParam(value = "period", required = false) String period) {
        return spend.spendTable(period);
    }

    @PostMapping("/api/admin/users/{id}/spend/reset")
    public Map<String, Object> reset(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return spend.reset(id, body);
    }
}
