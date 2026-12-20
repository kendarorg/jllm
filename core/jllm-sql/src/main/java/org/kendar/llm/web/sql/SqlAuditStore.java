package org.kendar.llm.web.sql;

import org.kendar.llm.harness.audit.AuditChain;
import org.kendar.llm.harness.audit.AuditHead;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;
import org.kendar.llm.harness.audit.AuditWriteException;
import org.kendar.llm.harness.audit.SequencedAuditStore;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link AuditStore} on {@code audit_events}. Rows are only inserted (there is no update statement) and deleted by
 * retention. {@code seq} orders the chain: a batch reads the last row and inserts after it in one transaction; two
 * servers inserting the same {@code seq} collide on the primary key and the loser retries on the new tail. Each row
 * keeps the hash of the row before it ({@code prev_hash}) and its own ({@code hash}), computed as in
 * {@link AuditChain}. The delivery cursors of {@link SequencedAuditStore} are the rows of {@code audit_forward}
 * ({@code sink}, {@code last_seq}, {@code updated_at}); retention keeps every row a cursor has not passed.
 */
public final class SqlAuditStore implements SequencedAuditStore {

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
            } catch (RuntimeException e) { // boundary: counted, then raised as an audit write failure
                if (Tx.isDuplicate(e) && attempt < RETRIES) continue; // another server appended meanwhile
                failures.addAndGet(records.size());
                throw new AuditWriteException("Audit write failed (" + records.size() + " records): " + e, e);
            }
        }
    }

    @Override
    public Optional<AuditHead> head() {
        return db.tx(tx -> tx.one("SELECT seq, id, hash, action FROM audit_events ORDER BY seq DESC LIMIT 1",
                rs -> new AuditHead(rs.getString("id"), rs.getLong("seq"), rs.getString("hash"), rs.getString("action"))));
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
        // keep the newest row as the chain anchor and every row a delivery cursor has not passed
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
            List<Cursor> behind = tx.query("SELECT sink, last_seq, updated_at FROM audit_forward WHERE last_seq < ? "
                    + "ORDER BY last_seq, sink", SqlAuditStore::cursor, keepFrom - 1);
            if (!behind.isEmpty()) {
                Cursor lowest = behind.get(0);
                long held = lowest.seq() + 1;
                if (tx.exists("SELECT 1 FROM audit_events WHERE seq >= ? AND seq < ?", held, keepFrom)) {
                    log.warn("Audit retention held back by the delivery cursor of '{}' (seq {}, last moved {}): the "
                                    + "records from seq {} are kept until they are delivered; delete its row of "
                                    + "audit_forward if the sink is no longer used", lowest.sink(), lowest.seq(),
                            lowest.updatedAt(), held);
                }
                keepFrom = held;
            }
            return tx.update("DELETE FROM audit_events WHERE seq < ?", keepFrom);
        });
    }

    @Override
    public List<SequencedRecord> readAfter(long seq, int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be 1 or more");
        return db.tx(tx -> tx.query("SELECT " + COLUMNS + " FROM audit_events WHERE seq > ? ORDER BY seq LIMIT ?",
                rs -> {
                    Row r = row(rs);
                    return new SequencedRecord(r.seq(), r.record());
                }, seq, limit));
    }

    @Override
    public long lastSeq() {
        return db.tx(tx -> tx.one("SELECT MAX(seq) AS m FROM audit_events",
                rs -> rs.getObject("m") == null ? 0L : rs.getLong("m")).orElse(0L));
    }

    @Override
    public Optional<Cursor> cursor(String sink) {
        return db.tx(tx -> tx.one("SELECT sink, last_seq, updated_at FROM audit_forward WHERE sink = ?",
                SqlAuditStore::cursor, sink));
    }

    @Override
    public void initCursor(String sink, long seq) {
        try {
            db.run(tx -> {
                if (tx.exists("SELECT 1 FROM audit_forward WHERE sink = ?", sink)) return;
                tx.update("INSERT INTO audit_forward (sink, last_seq, updated_at) VALUES (?, ?, ?)", sink, seq,
                        System.currentTimeMillis());
            });
        } catch (RuntimeException e) {
            if (!Tx.isDuplicate(e)) throw e; // another server created it meanwhile: that one stays
        }
    }

    @Override
    public boolean advanceCursor(String sink, long expected, long to) {
        return db.tx(tx -> tx.update("UPDATE audit_forward SET last_seq = ?, updated_at = ? WHERE sink = ? "
                + "AND last_seq = ?", to, System.currentTimeMillis(), sink, expected)) == 1;
    }

    @Override
    public List<Cursor> cursors() {
        return db.tx(tx -> tx.query("SELECT sink, last_seq, updated_at FROM audit_forward ORDER BY sink",
                SqlAuditStore::cursor));
    }

    @Override
    public AuditVerification verify() {
        // the anchors by the seq they name, each with the seq of its own row
        Map<Long, List<Anchor>> anchors = new HashMap<>();
        for (Row r : db.tx(tx -> tx.query("SELECT " + COLUMNS + " FROM audit_events WHERE action = ? ORDER BY seq",
                SqlAuditStore::row, AuditHead.ANCHOR))) {
            AuditHead h = AuditHead.ofAnchor(r.record());
            if (h != null) anchors.computeIfAbsent(h.seq(), k -> new ArrayList<>()).add(new Anchor(r.seq(), h));
        }
        Anchor confirmed = null;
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
                AuditHead last = confirmed == null ? null : confirmed.head();
                if (!first && !Objects.equals(prevHash, r.prev())) {
                    return AuditVerification.broken(checked, where, "The row does not carry the hash of the row before "
                            + "it: a row was removed or inserted", last);
                }
                if (!AuditChain.hash(r.record(), r.prev()).equals(r.hash())) {
                    return AuditVerification.broken(checked, where, "The row does not match its hash: it was changed",
                            last);
                }
                for (Anchor a : anchors.getOrDefault(r.seq(), List.of())) {
                    if (!a.head().id().equals(r.record().id()) || !a.head().hash().equals(r.hash())) {
                        return AuditVerification.broken(checked, where, "The row does not match the anchor at seq "
                                + a.seq() + ": the chain was rewritten at or before this row", last);
                    }
                    if (confirmed == null || a.seq() > confirmed.seq()) confirmed = a;
                }
                first = false;
                prevHash = r.hash();
                after = r.seq();
                checked++;
            }
            if (page.size() < PAGE) return AuditVerification.valid(checked, confirmed == null ? null : confirmed.head());
        }
    }

    /** An anchor row ({@code seq}) and the head it names. */
    private record Anchor(long seq, AuditHead head) {
    }

    @Override
    public long failures() {
        return failures.get();
    }

    /** The database belongs to {@link SqlStores}, which closes it. */
    @Override
    public void close() {
    }

    private static Cursor cursor(ResultSet rs) throws SQLException {
        return new Cursor(rs.getString("sink"), rs.getLong("last_seq"), Instant.ofEpochMilli(rs.getLong("updated_at")));
    }

    private static Row row(ResultSet rs) throws SQLException {
        AuditRecord r = new AuditRecord(rs.getString("id"), Instant.ofEpochMilli(rs.getLong("at")),
                rs.getString("actor"), rs.getString("action"), rs.getString("target"), rs.getString("detail"),
                rs.getString("node"), rs.getString("chat_id"));
        return new Row(rs.getLong("seq"), r, rs.getString("prev_hash"), rs.getString("hash"));
    }
}
