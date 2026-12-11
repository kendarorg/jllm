package org.kendar.llm.web.sql;

import org.kendar.llm.snapshot.SnapshotLink;
import org.kendar.llm.snapshot.SnapshotLinks;

import java.util.List;

/**
 * {@link SnapshotLinks} on {@code workspace_snapshots}: one row per snapshot (owner key and snapshot id), with the chat
 * step it matches, its size, what it added and how long it took. Shared by every node.
 */
public final class SqlSnapshotLinks implements SnapshotLinks {

    private static final String COLS = "chat_id, step, reason, owner_key, snapshot_id, backend, created_at, size_bytes, "
            + "added_bytes, duration_ms";

    private final Database db;

    public SqlSnapshotLinks(Database db) {
        this.db = db;
    }

    @Override
    public void record(SnapshotLink l) {
        db.run(tx -> tx.upsert("workspace_snapshots", List.of("owner_key", "snapshot_id"),
                List.of("chat_id", "step", "reason", "backend", "created_at", "size_bytes", "added_bytes", "duration_ms"),
                l.owner(), l.snapshotId(), l.chatId(), l.step(), l.reason(), l.backend(), l.createdAt(), l.size(),
                l.added(), l.durationMs()));
    }

    @Override
    public List<SnapshotLink> ofChat(String chatId) {
        return db.tx(tx -> tx.query("SELECT " + COLS + " FROM workspace_snapshots WHERE chat_id = ? "
                        + "ORDER BY created_at DESC, step DESC",
                rs -> new SnapshotLink(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getLong(7), rs.getLong(8), rs.getLong(9), rs.getLong(10)),
                chatId));
    }

    @Override
    public void deleteChat(String chatId) {
        db.run(tx -> tx.update("DELETE FROM workspace_snapshots WHERE chat_id = ?", chatId));
    }

    @Override
    public void deleteOwner(String owner) {
        db.run(tx -> tx.update("DELETE FROM workspace_snapshots WHERE owner_key = ?", owner));
    }

    @Override
    public void deleteSnapshot(String owner, String snapshotId) {
        db.run(tx -> tx.update("DELETE FROM workspace_snapshots WHERE owner_key = ? AND snapshot_id = ?", owner,
                snapshotId));
    }
}
