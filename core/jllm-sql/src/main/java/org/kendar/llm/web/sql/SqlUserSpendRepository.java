package org.kendar.llm.web.sql;

import org.kendar.llm.harness.identity.UserSpendRepository;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link UserSpendRepository} on {@code user_spend}, primary key (user, period). {@link #add} is one atomic upsert that
 * adds to the stored values in the database ({@code cost_usd = cost_usd + ?}), so several server instances never lose
 * each other's cost.
 */
public final class SqlUserSpendRepository implements UserSpendRepository {

    private final Database db;

    public SqlUserSpendRepository(Database db) {
        this.db = db;
    }

    @Override
    public void add(String userId, String periodKey, double costUsd, int unpricedTurns) {
        String insert = "INSERT INTO user_spend (user_id, period_key, cost_usd, unpriced_turns) VALUES (?, ?, ?, ?)";
        String sql = db.dialect() == Dialect.MYSQL
                ? insert + " AS new_row ON DUPLICATE KEY UPDATE cost_usd = user_spend.cost_usd + new_row.cost_usd, "
                + "unpriced_turns = user_spend.unpriced_turns + new_row.unpriced_turns"
                : insert + " ON CONFLICT (user_id, period_key) DO UPDATE SET "
                + "cost_usd = user_spend.cost_usd + excluded.cost_usd, "
                + "unpriced_turns = user_spend.unpriced_turns + excluded.unpriced_turns";
        db.run(tx -> tx.update(sql, userId, periodKey, costUsd, unpricedTurns));
    }

    @Override
    public Spend get(String userId, String periodKey) {
        return db.tx(tx -> tx.one("SELECT cost_usd, unpriced_turns FROM user_spend WHERE user_id = ? AND period_key = ?",
                rs -> new Spend(rs.getDouble(1), rs.getInt(2)), userId, periodKey)).orElse(Spend.ZERO);
    }

    @Override
    public Map<String, Spend> list(String periodKey) {
        Map<String, Spend> out = new LinkedHashMap<>();
        db.tx(tx -> tx.query("SELECT user_id, cost_usd, unpriced_turns FROM user_spend WHERE period_key = ? "
                        + "ORDER BY user_id", rs -> Map.entry(rs.getString(1), new Spend(rs.getDouble(2), rs.getInt(3))),
                periodKey)).forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    @Override
    public void reset(String userId, String periodKey) {
        db.run(tx -> tx.update("DELETE FROM user_spend WHERE user_id = ? AND period_key = ?", userId, periodKey));
    }

    @Override
    public void deleteUser(String userId) {
        db.run(tx -> tx.update("DELETE FROM user_spend WHERE user_id = ?", userId));
    }
}
