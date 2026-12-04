package org.kendar.llm.audit.siem;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.audit.AuditRecord;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Splunk HTTP Event Collector: one envelope per record, concatenated in one POST. */
public final class SplunkHecSink implements SiemSink {
    private final HttpPoster http;
    private final String index;
    private final String sourcetype;

    /**
     * @param url        the HEC event endpoint, e.g. {@code https://splunk:8088/services/collector/event}
     * @param token      the HEC token
     * @param index      target index; may be null (the token's default)
     * @param sourcetype source type; null gives {@code jllm:audit}
     */
    public SplunkHecSink(URI url, String token, String index, String sourcetype) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Splunk " + token);
        h.put("Content-Type", "application/json");
        this.http = new HttpPoster(url, h);
        this.index = index;
        this.sourcetype = sourcetype == null ? "jllm:audit" : sourcetype;
    }

    @Override
    public void send(List<AuditRecord> batch) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (AuditRecord r : batch) {
            ObjectNode e = Json.MAPPER.createObjectNode();
            e.put("time", r.at().toEpochMilli() / 1000.0);
            if (r.node() != null) e.put("host", r.node());
            e.put("sourcetype", sourcetype);
            if (index != null) e.put("index", index);
            e.putObject("fields").put("audit_id", r.id()); // indexed field: dedup in Splunk on audit_id
            e.set("event", Json.node(r));
            sb.append(Json.text(e));
        }
        http.post(sb.toString());
    }
}
