package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;
import org.kendar.llm.harness.audit.SequencedAuditStore;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.ByteStream;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The audit trail for administrators, read-only: a filtered page, an export (JSON lines or CSV) and the check of the
 * hash chain. Filters (query parameters): {@code from}, {@code to} (an instant such as {@code 2026-12-01T10:00:00Z}, or
 * a day {@code 2026-12-01}: from its start, to its end), {@code actor}, {@code action} (a prefix), {@code target};
 * paging {@code offset} and {@code limit} (default 100, at most 1000). Without an audit store every call answers 404.
 */
public final class AuditApi {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** Records an export writes at most. */
    public static final int MAX_EXPORT = 1_000_000;

    private final AuditStore store;

    /** @param store the audit store, or null when {@code jllm.audit.store=none} */
    public AuditApi(AuditStore store) {
        this.store = store;
    }

    /** A page: {@code records}, {@code offset}, {@code limit}, {@code more} (another page exists). */
    public Map<String, Object> list(Map<String, String> params) {
        AuditQuery q = query(params, 100);
        List<AuditRecord> page = store().query(q.page(q.offset(), Math.min(q.limit() + 1, AuditQuery.MAX_LIMIT)));
        boolean more = page.size() > q.limit();
        List<Map<String, Object>> records = new ArrayList<>();
        for (AuditRecord r : more ? page.subList(0, q.limit()) : page) records.add(view(r));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("records", records);
        out.put("offset", q.offset());
        out.put("limit", q.limit());
        out.put("more", more || (q.limit() == AuditQuery.MAX_LIMIT && page.size() == AuditQuery.MAX_LIMIT));
        return out;
    }

    /**
     * Every record matching the filters (paging ignored), newest first, up to {@value #MAX_EXPORT}.
     *
     * @param format {@code jsonl} (default) or {@code csv}
     */
    public ByteStream export(Map<String, String> params) {
        AuditQuery q = query(params, AuditQuery.MAX_LIMIT).page(0, AuditQuery.MAX_LIMIT);
        String format = params == null || params.get("format") == null ? "jsonl" : params.get("format").strip();
        boolean csv;
        switch (format) {
            case "jsonl" -> csv = false;
            case "csv" -> csv = true;
            default -> throw new ApiException(400, "format must be jsonl or csv");
        }
        AuditStore s = store();
        String name = "audit-" + LocalDate.now(ZoneOffset.UTC) + (csv ? ".csv" : ".jsonl");
        return new ByteStream(csv ? "text/csv; charset=utf-8" : "application/x-ndjson", null, name, out -> {
            if (csv) write(out, "id,at,actor,action,target,detail,node,chatId\n");
            int offset = 0;
            while (offset < MAX_EXPORT) {
                List<AuditRecord> page = s.query(q.page(offset, AuditQuery.MAX_LIMIT));
                for (AuditRecord r : page) write(out, csv ? csvLine(r) : MAPPER.writeValueAsString(view(r)) + "\n");
                if (page.size() < AuditQuery.MAX_LIMIT) break;
                offset += page.size();
            }
        });
    }

    /**
     * The check of the hash chain: {@code ok}, {@code checked}, when broken {@code brokenAt} and {@code message}, and
     * {@code lastAnchor} ({@code id}, {@code seq}, {@code hash} of the record the newest matching anchor names).
     */
    public Map<String, Object> verify() {
        AuditVerification v = store().verify();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", v.ok());
        out.put("checked", v.checked());
        if (!v.ok()) {
            out.put("brokenAt", v.brokenAt());
            out.put("message", v.message());
        }
        if (v.lastAnchor() != null) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("id", v.lastAnchor().id());
            a.put("seq", v.lastAnchor().seq());
            a.put("hash", v.lastAnchor().hash());
            out.put("lastAnchor", a);
        }
        out.put("failures", store().failures());
        return out;
    }

    /**
     * The delivery state of the SIEM forwarding: {@code lastSeq} (the newest record) and {@code sinks}, one entry per
     * delivery cursor with {@code sink}, {@code lastSeq} (the last record delivered), {@code pending} (records not yet
     * delivered), {@code updatedAt} (when the cursor last moved) and {@code ageMs} (how long it has not moved while
     * records are pending; 0 when nothing is pending). {@code sinks} is empty when the store keeps no cursors (the
     * file store).
     */
    public Map<String, Object> forwarding() {
        AuditStore s = store();
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> sinks = new ArrayList<>();
        if (s instanceof SequencedAuditStore q) {
            long last = q.lastSeq();
            long now = System.currentTimeMillis();
            out.put("lastSeq", last);
            for (SequencedAuditStore.Cursor c : q.cursors()) {
                long pending = Math.max(0, last - c.seq());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sink", c.sink());
                m.put("lastSeq", c.seq());
                m.put("pending", pending);
                m.put("updatedAt", c.updatedAt().toString());
                m.put("ageMs", pending == 0 ? 0 : Math.max(0, now - c.updatedAt().toEpochMilli()));
                sinks.add(m);
            }
        }
        out.put("sinks", sinks);
        return out;
    }

    private AuditStore store() {
        if (store == null) throw new ApiException(404, "There is no audit store (jllm.audit.store=none)");
        return store;
    }

    static AuditQuery query(Map<String, String> p, int defaultLimit) {
        Map<String, String> params = p == null ? Map.of() : p;
        int offset = number(params, "offset", 0);
        int limit = number(params, "limit", defaultLimit);
        if (offset < 0) throw new ApiException(400, "offset must be 0 or more");
        if (limit < 1 || limit > AuditQuery.MAX_LIMIT) {
            throw new ApiException(400, "limit must be 1 to " + AuditQuery.MAX_LIMIT);
        }
        return new AuditQuery(instant(params.get("from"), false), instant(params.get("to"), true), params.get("actor"),
                params.get("action"), params.get("target"), offset, limit);
    }

    private static int number(Map<String, String> params, String key, int dflt) {
        String v = params.get(key);
        if (v == null || v.isBlank()) return dflt;
        try {
            return Integer.parseInt(v.strip());
        } catch (NumberFormatException e) {
            throw new ApiException(400, key + " must be a number");
        }
    }

    /** An instant, or a day: its start ({@code from}) or the start of the next day ({@code to}). */
    private static Instant instant(String v, boolean endOfDay) {
        if (v == null || v.isBlank()) return null;
        String t = v.strip();
        try {
            if (t.length() == 10) {
                LocalDate d = LocalDate.parse(t);
                return (endOfDay ? d.plusDays(1) : d).atStartOfDay(ZoneOffset.UTC).toInstant();
            }
            return Instant.parse(t);
        } catch (DateTimeParseException e) {
            throw new ApiException(400, "Not an instant or a day (yyyy-MM-dd): " + t);
        }
    }

    private static Map<String, Object> view(AuditRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("at", r.at().toString());
        m.put("actor", r.actor());
        m.put("action", r.action());
        m.put("target", r.target());
        m.put("detail", r.detail());
        m.put("node", r.node());
        m.put("chatId", r.chatId());
        return m;
    }

    private static String csvLine(AuditRecord r) {
        return String.join(",", csv(r.id()), csv(r.at().toString()), csv(r.actor()), csv(r.action()), csv(r.target()),
                csv(r.detail()), csv(r.node()), csv(r.chatId())) + "\n";
    }

    /** RFC 4180 quoting; a value starting with {@code = + - @} gets a leading quote so a spreadsheet does not run it. */
    static String csv(String v) {
        if (v == null) return "";
        String s = v;
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            s = "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static void write(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
    }
}
