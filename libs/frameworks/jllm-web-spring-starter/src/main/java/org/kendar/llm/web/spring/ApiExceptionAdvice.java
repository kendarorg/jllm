package org.kendar.llm.web.spring;

import org.kendar.llm.harness.error.HarnessFailure;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.Gate;
import org.kendar.llm.web.commons.limits.RateLimitedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A failed handler call answers its status with {@code {"error": message}}; a limit hit answers 429 with
 * {@code {"error":"rate_limited","limit":...,"retryAfter":...}} and {@code Retry-After}.
 */
@RestControllerAdvice
public class ApiExceptionAdvice {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionAdvice.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, String>> failed(ApiException e) {
        return ResponseEntity.status(e.status()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(RateLimitedException.class)
    public ResponseEntity<Map<String, Object>> limited(RateLimitedException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", Gate.RATE_LIMITED);
        body.put("limit", e.limit());
        body.put("retryAfter", e.retryAfter());
        body.put("message", e.getMessage());
        var out = ResponseEntity.status(429).contentType(MediaType.APPLICATION_JSON);
        if (e.retryAfter() > 0) out = out.header("Retry-After", String.valueOf(e.retryAfter()));
        return out.body(body);
    }

    /**
     * Anything else a handler throws: logged with its stack, answered 500 with the type only (the message can carry
     * paths or SQL). A deliberate failure is mapped by its handler before it gets here; Spring's own exceptions
     * (bad body, bad parameter, ...) are handed back to its default resolvers, which map them to their 4xx.
     */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, String>> unexpected(RuntimeException e) {
        if (e.getClass().getName().startsWith("org.springframework.")) throw e;
        log.warn("Unexpected failure in a handler", e);
        return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", HarnessFailure.publicMessage(e)));
    }
}
