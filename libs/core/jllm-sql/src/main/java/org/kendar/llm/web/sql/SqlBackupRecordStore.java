package org.kendar.llm.web.sql;

import org.kendar.llm.harness.sandbox.BackupRecord;
import org.kendar.llm.harness.sandbox.BackupRecordStore;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * {@link BackupRecordStore} on {@code sandbox_backups}: one row per owner key ({@code chat/<id>} or
 * {@code user/<id>}), the record in its columns. A row stays when its chat or user is gone: the sandbox clears it when
 * it deletes the snapshots and the image, so none is left behind.
 */
public final class SqlBackupRecordStore implements BackupRecordStore {

    private static final String COLS = "image, snapshot, docker_host, created_at, expires_at, user_id";

    private final Database db;

    public SqlBackupRecordStore(Database db) {
        this.db = db;
    }

    @Override
    public Optional<BackupRecord> get(String ownerKey) {
        return db.tx(tx -> tx.one("SELECT " + COLS + " FROM sandbox_backups WHERE owner_key = ?",
                rs -> new BackupRecord(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getLong(5), rs.getString(6)), ownerKey));
    }

    @Override
    public void put(String ownerKey, BackupRecord r) {
        db.run(tx -> tx.upsert("sandbox_backups", List.of("owner_key"),
                List.of("image", "snapshot", "docker_host", "created_at", "expires_at", "user_id"),
                ownerKey, r.image(), r.snapshot(), r.dockerHost(), r.createdAt(), r.expiresAt(), r.userId()));
    }

    @Override
    public void clear(String ownerKey) {
        db.run(tx -> tx.update("DELETE FROM sandbox_backups WHERE owner_key = ?", ownerKey));
    }

    @Override
    public Set<String> keys() {
        return new HashSet<>(db.tx(tx -> tx.query("SELECT owner_key FROM sandbox_backups", rs -> rs.getString(1))));
    }
}
