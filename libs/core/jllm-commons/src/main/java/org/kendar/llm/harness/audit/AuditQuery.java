package org.kendar.llm.harness.audit;

import java.time.Instant;

/**
 * A page of audit records, newest first. Null filters match everything.
 *
 * @param from         records at or after this instant, or null
 * @param to           records before this instant, or null
 * @param actor        exact actor, or null
 * @param actionPrefix the action starts with this text ({@code auth.} matches {@code auth.signin}), or null
 * @param target       exact target, or null
 * @param offset       records skipped, 0 or more
 * @param limit        records returned at most, 1 to {@link #MAX_LIMIT}
 */
public record AuditQuery(Instant from, Instant to, String actor, String actionPrefix, String target, int offset,
                         int limit) {

    /** The largest page. */
    public static final int MAX_LIMIT = 1000;

    public AuditQuery {
        if (offset < 0) throw new IllegalArgumentException("offset must be 0 or more");
        if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("limit must be 1 to " + MAX_LIMIT);
        actor = blankToNull(actor);
        actionPrefix = blankToNull(actionPrefix);
        target = blankToNull(target);
    }

    /** Everything, first page of {@code limit}. */
    public static AuditQuery all(int limit) {
        return new AuditQuery(null, null, null, null, null, 0, limit);
    }

    /** The same filters, another page. */
    public AuditQuery page(int offset, int limit) {
        return new AuditQuery(from, to, actor, actionPrefix, target, offset, limit);
    }

    /** Whether the record passes the filters (paging aside). */
    public boolean matches(AuditRecord r) {
        if (from != null && r.at().isBefore(from)) return false;
        if (to != null && !r.at().isBefore(to)) return false;
        if (actor != null && !actor.equals(r.actor())) return false;
        if (actionPrefix != null && !r.action().startsWith(actionPrefix)) return false;
        return target == null || target.equals(r.target());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
