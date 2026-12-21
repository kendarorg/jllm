package org.kendar.llm.audit.siem;

import org.kendar.llm.harness.audit.AuditRecord;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Generic: POSTs the batch as JSON lines (one record per line) to any URL. */
public final class HttpJsonSink implements SiemSink {
    private final HttpPoster http;

    /** @param headers extra headers (authorization); may be null */
    public HttpJsonSink(URI url, Map<String, String> headers) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/x-ndjson");
        if (headers != null) h.putAll(headers);
        this.http = new HttpPoster(url, h);
    }

    @Override
    public void send(List<AuditRecord> batch) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (AuditRecord r : batch) sb.append(Json.text(Json.node(r))).append('\n');
        http.post(sb.toString());
    }
}
