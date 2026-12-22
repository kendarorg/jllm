package org.kendar.llm.web.commons.limits;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * The rate limits of a role: the {@code limits} entry of the role settings. Every user of the role gets them for
 * themselves (counters per user). 0 = no limit, the default of each key.
 *
 * @param requestsPerMinute    authenticated API requests
 * @param runsPerHour          chat turns and flow runs started
 * @param concurrentRuns       runs in flight
 * @param toolCallsPerDay      tool calls, all chats
 * @param sandboxMinutesPerDay wall time of sandbox commands
 * @param uploadBytesPerDay    uploaded bytes
 * @param chats                chats owned, in total
 */
public record RoleLimits(long requestsPerMinute, long runsPerHour, long concurrentRuns, long toolCallsPerDay,
                         long sandboxMinutesPerDay, long uploadBytesPerDay, long chats) {

    /** The key of the role settings. */
    public static final String SETTING = "limits";

    /** The keys, in the order they are shown. */
    public static final List<String> KEYS = List.of("requestsPerMinute", "runsPerHour", "concurrentRuns",
            "toolCallsPerDay", "sandboxMinutesPerDay", "uploadBytesPerDay", "chats");

    /** No limit at all. */
    public static final RoleLimits NONE = new RoleLimits(0, 0, 0, 0, 0, 0, 0);

    /** The most a value can be: far below anything a counter overflows at. */
    private static final long MAX = 1_000_000_000_000L;

    public RoleLimits {
        for (String k : KEYS) {
            long v = value(k, requestsPerMinute, runsPerHour, concurrentRuns, toolCallsPerDay, sandboxMinutesPerDay,
                    uploadBytesPerDay, chats);
            if (v < 0 || v > MAX) throw new IllegalArgumentException("limits." + k + " must be a whole number from 0 to " + MAX
                    + " (0 = no limit)");
        }
    }

    private static long value(String key, long... all) {
        return all[KEYS.indexOf(key)];
    }

    /** The value of one key. */
    public long get(String key) {
        return value(key, requestsPerMinute, runsPerHour, concurrentRuns, toolCallsPerDay, sandboxMinutesPerDay,
                uploadBytesPerDay, chats);
    }

    /** Whether no key limits anything. */
    public boolean none() {
        return KEYS.stream().allMatch(k -> get(k) == 0);
    }

    /** The limits of a role: its {@code limits} setting, none when absent. @throws IllegalArgumentException for a bad entry */
    public static RoleLimits of(Map<String, JsonNode> roleSettings) {
        JsonNode n = roleSettings == null ? null : roleSettings.get(SETTING);
        return n == null || n.isNull() ? NONE : parse(n);
    }

    /** @throws IllegalArgumentException when the node is not an object of known keys with whole numbers {@code >= 0} */
    public static RoleLimits parse(JsonNode n) {
        if (n == null || !n.isObject()) throw new IllegalArgumentException("'" + SETTING + "' must be an object");
        for (var it = n.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (!KEYS.contains(k)) throw new IllegalArgumentException("Unknown limits setting '" + k + "'");
        }
        long[] v = new long[KEYS.size()];
        for (int i = 0; i < v.length; i++) {
            JsonNode x = n.get(KEYS.get(i));
            if (x == null || x.isNull()) continue;
            if (!x.isIntegralNumber() || !x.canConvertToLong()) {
                throw new IllegalArgumentException("limits." + KEYS.get(i) + " must be a whole number >= 0 (0 = no limit)");
            }
            v[i] = x.asLong();
        }
        return new RoleLimits(v[0], v[1], v[2], v[3], v[4], v[5], v[6]);
    }

    /** The stored form: only the keys that limit something. */
    public ObjectNode toJson() {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        for (String k : KEYS) if (get(k) > 0) out.put(k, get(k));
        return out;
    }
}
