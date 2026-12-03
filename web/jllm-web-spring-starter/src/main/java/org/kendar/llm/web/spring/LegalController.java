package org.kendar.llm.web.spring;

import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.legal.LegalApi;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** The legal pages (public) and the acceptance of the signed-in user ({@link LegalApi}). */
@RestController
public class LegalController {

    private final LegalApi api;

    public LegalController(LegalApi api) {
        this.api = api;
    }

    @GetMapping("/api/legal")
    public Map<String, Object> pages() {
        return api.view();
    }

    @GetMapping("/api/me/legal")
    public Map<String, Object> status(@RequestAttribute(value = Principal.ATTR, required = false) Principal me) {
        return api.status(me);
    }

    @PostMapping("/api/me/legal/accept")
    public Map<String, Object> accept(@RequestBody Map<String, Object> body,
                                      @RequestAttribute(value = Principal.ATTR, required = false) Principal me) {
        return api.accept(body, me);
    }
}
