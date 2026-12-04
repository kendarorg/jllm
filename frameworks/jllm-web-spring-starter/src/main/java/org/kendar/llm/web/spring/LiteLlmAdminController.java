package org.kendar.llm.web.spring;

import org.kendar.llm.web.commons.admin.LiteLlmKeys;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** {@code /api/admin/litellm}: the keys the LiteLLM proxy holds for the users. The admin gate has run. */
@RestController
@RequestMapping("/api/admin/litellm")
public class LiteLlmAdminController {

    private final LiteLlmKeys keys;

    public LiteLlmAdminController(LiteLlmKeys keys) {
        this.keys = keys;
    }

    @PostMapping("/sync")
    public Map<String, Object> sync(@RequestParam(value = "user", required = false) String user) {
        return keys.syncNow(user);
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return keys.status();
    }
}
