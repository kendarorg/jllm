package org.kendar.llm.web.spring;

import org.kendar.llm.web.commons.admin.AuditApi;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.Map;

/**
 * {@code /api/admin/audit}: the audit trail, read-only (the admin gate has already run). {@code GET} a filtered page,
 * {@code GET /export?format=jsonl|csv} a download, {@code GET /verify} the check of the hash chain,
 * {@code GET /forwarding} the delivery lag of each SIEM sink.
 */
@RestController
@RequestMapping("/api/admin/audit")
public class AuditController {

    private final AuditApi audit;

    public AuditController(AuditApi audit) {
        this.audit = audit;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam Map<String, String> params) {
        return audit.list(params);
    }

    @GetMapping("/export")
    public ResponseEntity<StreamingResponseBody> export(@RequestParam Map<String, String> params) {
        return Responses.download(audit.export(params));
    }

    @GetMapping("/verify")
    public Map<String, Object> verify() {
        return audit.verify();
    }

    @GetMapping("/forwarding")
    public Map<String, Object> forwarding() {
        return audit.forwarding();
    }
}
