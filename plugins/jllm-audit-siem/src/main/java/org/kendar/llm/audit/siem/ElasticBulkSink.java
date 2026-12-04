package org.kendar.llm.audit.siem;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.audit.AuditRecord;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Elasticsearch / OpenSearch {@code _bulk}. The record id is the document id, so a retried batch overwrites rather
 * than duplicates (`index` op, not `create`, which would answer 409 per repeated record).
 */
public final class ElasticBulkSink implements SiemSink {
    private final HttpPoster http;
    private final String index;

    /**
     * @param baseUrl the cluster, e.g. {@code https://es:9200}
     * @param index   index or data stream name
     * @param apiKey  value for {@code Authorization: ApiKey ...}; may be null
     */
    public ElasticBulkSink(URI baseUrl, String index, String apiKey) {
        String b = baseUrl.toString();
        URI bulk = URI.create((b.endsWith("/") ? b : b + "/") + "_bulk");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/x-ndjson");
        if (apiKey != null) h.put("Authorization", "ApiKey " + apiKey);
        this.http = new HttpPoster(bulk, h);
        this.index = index;
    }

    @Override
    public void send(List<AuditRecord> batch) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (AuditRecord r : batch) {
            ObjectNode action = Json.MAPPER.createObjectNode();
            ObjectNode meta = action.putObject("index");
            meta.put("_index", index);
            meta.put("_id", r.id());
            ObjectNode doc = Json.node(r);
            doc.put("@timestamp", r.at().toString());
            sb.append(Json.text(action)).append('\n').append(Json.text((JsonNode) doc)).append('\n');
        }
        http.post(sb.toString());
    }
}
