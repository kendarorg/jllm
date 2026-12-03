package org.kendar.llm.web.spring;

import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.admin.FeedbackApi;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** In-app feedback ({@link FeedbackApi}): any signed-in user sends it, administrators list and export it. */
@RestController
public class FeedbackController {

    private final FeedbackApi api;

    public FeedbackController(FeedbackApi api) {
        this.api = api;
    }

    @PostMapping("/api/feedback")
    public Map<String, Object> submit(@RequestBody Map<String, Object> body,
                                      @RequestAttribute(value = Principal.ATTR, required = false) Principal me) {
        return api.submit(body, me);
    }

    @GetMapping("/api/admin/feedback")
    public Map<String, Object> list(@RequestParam(value = "kind", required = false) String kind,
                                    @RequestParam(value = "limit", required = false) Integer limit) {
        return api.list(kind, limit);
    }

    @GetMapping("/api/admin/feedback.csv")
    public ResponseEntity<byte[]> csv(@RequestParam(value = "kind", required = false) String kind) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, new MediaType("text", "csv", StandardCharsets.UTF_8).toString())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"feedback.csv\"")
                .body(api.csv(kind).getBytes(StandardCharsets.UTF_8));
    }
}
