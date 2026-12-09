package org.kendar.llm.web.spring;

import org.kendar.llm.web.commons.HealthApi;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * {@code /api/health/live} and {@code /api/health/ready}: anonymous probes, no detail (the gate lets them through).
 * {@code /api/admin/health}: the checks with status, duration and error (the admin gate has already run).
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    private final HealthApi health;

    public HealthController(HealthApi health) {
        this.health = health;
    }

    @GetMapping("/health/live")
    public Map<String, Object> live() {
        return health.live();
    }

    @GetMapping("/health/ready")
    public ResponseEntity<Map<String, Object>> ready() {
        return Responses.entity(health.ready());
    }

    @GetMapping("/admin/health")
    public Map<String, Object> detail() {
        return health.detail();
    }
}
