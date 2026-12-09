package org.kendar.llm.web.sql;

import org.kendar.llm.harness.audit.AuditChain;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link AuditStore} on {@code audit_events}. Rows are only inserted (there is no update statement) and deleted by
 * retention. {@code seq} orders the chain: a batch reads the last row and inserts after it in one transaction; two
 * servers inserting the same {@code seq} collide on the primary key and the loser retries on the new tail. Each row
 * keeps the hash of the row before it ({@code prev_hash}) and its own ({@code hash}), computed as in
 * {@link AuditChain}.
 */
public final class SqlAuditStore implements AuditStore {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SqlAuditStore.class);
    private static final int RETRIES = 5;
    private static final int PAGE = 1000;
    private static final String COLUMNS = "seq, id, at, actor, action, target, detail, node, chat_id, prev_hash, hash";

    private final Database db;
    private final AtomicLong failures = new AtomicLong();

    public SqlAuditStore(Database db) {
        this.db = db;
    }

    private record Tail(long seq, String hash) {
    }

    private record Row(long seq, AuditRecord record, String prev, String hash) {
    }

    @Override
    public void append(List<AuditRecord> records) {
        if (records.isEmpty()) return;
        for (int attempt = 1; ; attempt++) {
            try {
                db.run(tx -> {
                    Tail tail = tx.one("SELECT seq, hash FROM audit_events ORDER BY seq DESC LIMIT 1",
                            rs -> new Tail(rs.getLong(1), rs.getString(2))).orElse(new Tail(0, null));
                    long seq = tail.seq();
                    String prev = tail.hash();
                    for (AuditRecord r : records) {
                        String hash = AuditChain.hash(r, prev);
                        tx.update("INSERT INTO audit_events (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                ++seq, r.id(), r.at().toEpochMilli(), r.actor(), r.action(), r.target(), r.detail(),
                                r.node(), r.chatId(), prev, hash);
                        prev = hash;
                    }
                });
                return;
            } catch (RuntimeException e) { // boundary: an audit write never fails the caller
                if (Tx.isDuplicate(e) && attempt < RETRIES) continue; // another server appended meanwhile
                failures.addAndGet(records.size());
                log.warn("Audit write failed ({} records): {}", records.size(), e.toString());
                return;
            }
        }
    }

    @Override
    public List<AuditRecord> query(AuditQuery q) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM audit_events WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (q.from() != null) {
            sql.append(" AND at >= ?");
            args.add(q.from().toEpochMilli());
        }
        if (q.to() != null) {
            sql.append(" AND at < ?");
            args.add(q.to().toEpochMilli());
        }
        if (q.actor() != null) {
            sql.append(" AND actor = ?");
            args.add(q.actor());
        }
        if (q.actionPrefix() != null) {
            sql.append(" AND action LIKE ? ESCAPE '!'");
            args.add(q.actionPrefix().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        if (q.target() != null) {
            sql.append(" AND target = ?");
            args.add(q.target());
        }
        sql.append(" ORDER BY at DESC, seq DESC LIMIT ? OFFSET ?");
        args.add(q.limit());
        args.add(q.offset());
        return db.tx(tx -> tx.query(sql.toString(), rs -> row(rs).record(), args.toArray()));
    }

    @Override
    public int purgeBefore(Instant cutoff) {
        // `at` is each node's own clock, the chain is ordered by seq: purge a contiguous prefix by seq, never by `at`,
        // and keep the newest row as the chain anchor
        return db.tx(tx -> {
            List<Long> min = tx.query("SELECT MIN(seq) AS m FROM audit_events WHERE at >= ?",
                    rs -> rs.getObject("m") == null ? null : rs.getLong("m"), cutoff.toEpochMilli());
            Long keepFrom = min.isEmpty() ? null : min.get(0);
            if (keepFrom == null) {
                List<Long> max = tx.query("SELECT MAX(seq) AS m FROM audit_events",
                        rs -> rs.getObject("m") == null ? null : rs.getLong("m"));
                keepFrom = max.isEmpty() ? null : max.get(0);
            }
            if (keepFrom == null) return 0;
            return tx.update("DELETE FROM audit_events WHERE seq < ?", keepFrom);
        });
    }

    @Override
    public AuditVerification verify() {
        long checked = 0;
        long after = Long.MIN_VALUE;
        String prevHash = null;
        boolean first = true;
        while (true) {
            long from = after;
            List<Row> page = db.tx(tx -> tx.query("SELECT " + COLUMNS + " FROM audit_events WHERE seq > ? ORDER BY seq "
                    + "LIMIT ?", SqlAuditStore::row, from, PAGE));
            for (Row r : page) {
                String where = "seq " + r.seq() + " (" + r.record().id() + ")";
                if (!first && !Objects.equals(prevHash, r.prev())) {
                    return AuditVerification.broken(checked, where, "The row does not carry the hash of the row before "
                            + "it: a row was removed or inserted");
                }
                if (!AuditChain.hash(r.record(), r.prev()).equals(r.hash())) {
                    return AuditVerification.broken(checked, where, "The row does not match its hash: it was changed");
                }
                first = false;
                prevHash = r.hash();
                after = r.seq();
                checked++;
            }
            if (page.size() < PAGE) return AuditVerification.valid(checked);
        }
    }

    @Override
    public long failures() {
        return failures.get();
    }

    /** The database belongs to {@link SqlStores}, which closes it. */
    @Override
    public void close() {
    }

    private static Row row(ResultSet rs) throws SQLException {
        AuditRecord r = new AuditRecord(rs.getString("id"), Instant.ofEpochMilli(rs.getLong("at")),
                rs.getString("actor"), rs.getString("action"), rs.getString("target"), rs.getString("detail"),
                rs.getString("node"), rs.getString("chat_id"));
        return new Row(rs.getLong("seq"), r, rs.getString("prev_hash"), rs.getString("hash"));
    }
}
