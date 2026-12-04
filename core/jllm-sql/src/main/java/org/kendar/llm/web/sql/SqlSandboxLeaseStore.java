package org.kendar.llm.web.sql;

import org.kendar.llm.harness.sandbox.SandboxLeaseStore;

import java.util.Optional;

/**
 * {@link SandboxLeaseStore} on {@code sandbox_leases}, primary key the owner key. {@link #tryAcquire} is one upsert
 * that only changes an existing row when it is ours or expired ({@code ON CONFLICT ... WHERE} on SQLite and
 * PostgreSQL, {@code IF()} assignments on MySQL, whose node column goes first as it evaluates left to right); the
 * winner is then read back, which stays true as long as the lease lasts.
 */
public final class SqlSandboxLeaseStore implements SandboxLeaseStore {

    private final Database db;

    public SqlSandboxLeaseStore(Database db) {
        this.db = db;
    }

    @Override
    public boolean tryAcquire(String key, String container, String dockerHost, String nodeId, long now, long leaseMillis) {
        long until = now + leaseMillis;
        String insert = "INSERT INTO sandbox_leases (owner_key, container, docker_host, node_id, last_used, lease_until) "
                + "VALUES (?, ?, ?, ?, ?, ?)";
        return db.tx(tx -> {
            if (db.dialect() == Dialect.MYSQL) {
                tx.update(insert + " AS new_row ON DUPLICATE KEY UPDATE "
                        + "node_id = IF(sandbox_leases.node_id = ? OR sandbox_leases.lease_until < ?, new_row.node_id, sandbox_leases.node_id), "
                        + "container = IF(sandbox_leases.node_id = ?, new_row.container, sandbox_leases.container), "
                        + "docker_host = IF(sandbox_leases.node_id = ?, new_row.docker_host, sandbox_leases.docker_host), "
                        + "lease_until = IF(sandbox_leases.node_id = ?, new_row.lease_until, sandbox_leases.lease_until)",
                        key, container, dockerHost, nodeId, now, until, nodeId, now, nodeId, nodeId, nodeId);
            } else {
                tx.update(insert + " ON CONFLICT (owner_key) DO UPDATE SET container = excluded.container, "
                        + "docker_host = excluded.docker_host, node_id = excluded.node_id, "
                        + "lease_until = excluded.lease_until WHERE sandbox_leases.node_id = excluded.node_id "
                        + "OR sandbox_leases.lease_until < ?", key, container, dockerHost, nodeId, now, until, now);
            }
            return tx.exists("SELECT 1 FROM sandbox_leases WHERE owner_key = ? AND node_id = ?", key, nodeId);
        });
    }

    @Override
    public boolean renew(String key, String nodeId, long now, long leaseMillis) {
        return db.tx(tx -> tx.update("UPDATE sandbox_leases SET lease_until = ? WHERE owner_key = ? AND node_id = ?",
                now + leaseMillis, key, nodeId)) > 0;
    }

    @Override
    public void touch(String key, long lastUsed) {
        db.run(tx -> tx.update("UPDATE sandbox_leases SET last_used = ? WHERE owner_key = ? AND last_used < ?",
                lastUsed, key, lastUsed));
    }

    @Override
    public void release(String key) {
        db.run(tx -> tx.update("DELETE FROM sandbox_leases WHERE owner_key = ?", key));
    }

    @Override
    public Optional<Lease> get(String key) {
        return db.tx(tx -> tx.one("SELECT container, docker_host, node_id, last_used, lease_until FROM sandbox_leases "
                + "WHERE owner_key = ?", rs -> new Lease(key, rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getLong(4), rs.getLong(5)), key));
    }
}
