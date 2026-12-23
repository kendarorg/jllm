package org.kendar.llm.web.spring;

import org.kendar.llm.web.commons.admin.AdminWarnings;
import org.kendar.llm.web.commons.admin.UsageApi;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** Usage per user for administrators ({@link UsageApi}); the admin gate has run for {@code /api/admin/**}. */
@RestController
public class UsageController {

    private final UsageApi api;
    private final AdminWarnings warnings;

    public UsageController(UsageApi api, AdminWarnings warnings) {
        this.api = api;
        this.warnings = warnings;
    }

    /** {@code GET /api/admin/warnings}: configuration that is dangerous on a public instance. */
    @GetMapping("/api/admin/warnings")
    public List<Map<String, String>> warnings() {
        return warnings.list();
    }

    @GetMapping("/api/admin/usage")
    public Map<String, Object> usage(@RequestParam(value = "period", required = false) String period) {
        return api.usage(period);
    }

    @GetMapping("/api/admin/usage.csv")
    public ResponseEntity<byte[]> csv(@RequestParam(value = "period", required = false) String period) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, new MediaType("text", "csv", StandardCharsets.UTF_8).toString())
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"usage.csv\"")
                .body(api.csv(period).getBytes(StandardCharsets.UTF_8));
    }
}
