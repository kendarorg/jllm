package org.kendar.llm.audit.siem;

import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.SequencedAuditStore;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds the forwarder from {@code jllm.audit.siem.*} settings. A wrong value throws
 * {@link IllegalArgumentException} naming the key, so the start fails rather than forwarding nowhere.
 * <pre>
 * type        none (default) | splunk | elastic | syslog | http
 * url         splunk: HEC event endpoint; elastic: cluster base url; http: endpoint
 * token       splunk: HEC token (required); elastic: API key; http: value of the Authorization header
 * index       splunk (optional) / elastic (default jllm-audit)
 * sourcetype  splunk (default jllm:audit)
 * host, port  syslog (port default 514, 6514 with tls)
 * transport   syslog: udp | tcp (default) | tls
 * app         syslog app name (default jllm)
 * name        delivery cursor name (default the type); servers shipping to the same SIEM share it
 * start       tail (default) | beginning: where a new cursor starts (after the newest record, or before the oldest)
 * batch 100     backoffMs 500     pollMs 1000
 * </pre>
 * Forwarding needs a {@link SequencedAuditStore} (the SQL audit store): it ships from the store's table.
 */
public final class SiemSinks {
    public static final String PREFIX = "jllm.audit.siem.";

    /** Every key below {@link #PREFIX}, for hosts that copy settings from their own configuration. */
    public static final java.util.List<String> KEYS = java.util.List.of("type", "url", "token", "index", "sourcetype",
            "host", "port", "transport", "app", "name", "start", "batch", "backoffMs", "pollMs");

    private SiemSinks() {
    }

    /** True when {@code type} asks for forwarding. */
    public static boolean enabled(Map<String, String> settings) {
        String t = get(settings, "type");
        return t != null && !t.equalsIgnoreCase("none");
    }

    /** The sink described by the settings; null when {@code type} is absent or {@code none}. */
    public static SiemSink sink(Map<String, String> settings) {
        if (!enabled(settings)) return null;
        String type = get(settings, "type").toLowerCase();
        switch (type) {
            case "splunk":
                return new SplunkHecSink(url(settings), required(settings, "token"), get(settings, "index"),
                        get(settings, "sourcetype"));
            case "elastic":
                return new ElasticBulkSink(url(settings), orDefault(get(settings, "index"), "jllm-audit"),
                        get(settings, "token"));
            case "http": {
                Map<String, String> h = new LinkedHashMap<>();
                if (get(settings, "token") != null) h.put("Authorization", get(settings, "token"));
                return new HttpJsonSink(url(settings), h);
            }
            case "syslog": {
                SyslogSink.Transport t;
                try {
                    t = SyslogSink.Transport.valueOf(orDefault(get(settings, "transport"), "tcp").toUpperCase());
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(PREFIX + "transport must be udp, tcp or tls");
                }
                int port = integer(settings, "port", t == SyslogSink.Transport.TLS ? 6514 : 514, 1, 65535);
                return new SyslogSink(t, required(settings, "host"), port, get(settings, "app"));
            }
            default:
                throw new IllegalArgumentException(PREFIX + "type must be none, splunk, elastic, syslog or http");
        }
    }

    /** The forwarder options from the settings. */
    public static ForwardingAuditStore.Options options(Map<String, String> settings) {
        ForwardingAuditStore.Start start = switch (orDefault(get(settings, "start"), "tail").toLowerCase()) {
            case "tail" -> ForwardingAuditStore.Start.TAIL;
            case "beginning" -> ForwardingAuditStore.Start.BEGINNING;
            default -> throw new IllegalArgumentException(PREFIX + "start must be tail or beginning");
        };
        return new ForwardingAuditStore.Options(
                integer(settings, "batch", 100, 1, 10_000),
                integer(settings, "backoffMs", 500, 0, 60_000),
                integer(settings, "pollMs", 1_000, 1, 600_000),
                start);
    }

    /** The delivery cursor name: {@code name}, by default the type. */
    public static String name(Map<String, String> settings) {
        String n = orDefault(get(settings, "name"), get(settings, "type"));
        if (n == null || n.length() > 255) throw new IllegalArgumentException(PREFIX + "name must be 1 to 255 characters");
        return n;
    }

    /**
     * {@code store} wrapped in a forwarder, or {@code store} itself when forwarding is off.
     *
     * @throws IllegalArgumentException when forwarding is on and the store is not a {@link SequencedAuditStore}
     */
    public static AuditStore wrap(AuditStore store, Map<String, String> settings) {
        if (!enabled(settings)) return store;
        if (!(store instanceof SequencedAuditStore sequenced)) {
            throw new IllegalArgumentException(PREFIX + "type needs the SQL audit store (jllm.audit.store=sql): the "
                    + "forwarder ships from its table and keeps its delivery cursor there");
        }
        ForwardingAuditStore.Options options = options(settings);
        String name = name(settings);
        return new ForwardingAuditStore(sequenced, name, sink(settings), options);
    }

    private static URI url(Map<String, String> s) {
        try {
            return URI.create(required(s, "url"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(PREFIX + "url is not a valid URL");
        }
    }

    private static String get(Map<String, String> s, String key) {
        String v = s.get(PREFIX + key);
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static String required(Map<String, String> s, String key) {
        String v = get(s, key);
        if (v == null) throw new IllegalArgumentException(PREFIX + key + " is required for type " + get(s, "type"));
        return v;
    }

    private static String orDefault(String v, String d) {
        return v == null ? d : v;
    }

    private static int integer(Map<String, String> s, String key, int def, int min, int max) {
        String v = get(s, key);
        if (v == null) return def;
        try {
            int n = Integer.parseInt(v);
            if (n < min || n > max) throw new NumberFormatException();
            return n;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(PREFIX + key + " must be a number from " + min + " to " + max);
        }
    }
}
