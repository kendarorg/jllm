package org.kendar.llm.web.sql;

import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.SpendingManager;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link SpendingManager} on {@code user_spend}, primary key (user, period). Every change is done in the database
 * ({@code cost_usd = cost_usd + ?}), so several server instances never lose each other's cost. {@link #begin} is one
 * transaction: the row of the limit period is ensured, then {@code UPDATE ... WHERE cost_usd < limit} takes its row
 * lock and admits only a turn that starts below the limit (0 rows updated = refused).
 */
public final class SqlSpendingManager implements SpendingManager {

    private final Database db;
    private final Clock clock;

    public SqlSpendingManager(Database db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    private List<String> keys() {
        Instant now = Instant.now(clock);
        List<String> keys = new ArrayList<>();
        for (CostBudget.Period p : CostBudget.Period.values()) keys.add(p.key(now));
        return keys;
    }

    /** The insert-or-add statement of the dialect: parameters user, period, cost, unpriced turns. */
    private String upsert() {
        String insert = "INSERT INTO user_spend (user_id, period_key, cost_usd, unpriced_turns) VALUES (?, ?, ?, ?)";
        return db.dialect() == Dialect.MYSQL
                ? insert + " AS new_row ON DUPLICATE KEY UPDATE cost_usd = user_spend.cost_usd + new_row.cost_usd, "
                + "unpriced_turns = user_spend.unpriced_turns + new_row.unpriced_turns"
                : insert + " ON CONFLICT (user_id, period_key) DO UPDATE SET "
                + "cost_usd = user_spend.cost_usd + excluded.cost_usd, "
                + "unpriced_turns = user_spend.unpriced_turns + excluded.unpriced_turns";
    }

    @Override
    public Admission begin(String userId, String limitPeriodKey, double limitUsd, double provisionalUsd) {
        List<String> keys = keys();
        String upsert = upsert();
        double limit = Double.isInfinite(limitUsd) || Double.isNaN(limitUsd) ? Double.MAX_VALUE : limitUsd;
        return db.tx(tx -> {
            tx.update(upsert, userId, limitPeriodKey, 0.0, 0); // the row to lock, zero when new
            int admitted = tx.update("UPDATE user_spend SET cost_usd = cost_usd + ? "
                    + "WHERE user_id = ? AND period_key = ? AND cost_usd < ?", provisionalUsd, userId, limitPeriodKey,
                    limit);
            Spend now = tx.one("SELECT cost_usd, unpriced_turns FROM user_spend WHERE user_id = ? AND period_key = ?",
                    rs -> new Spend(rs.getDouble(1), rs.getInt(2)), userId, limitPeriodKey).orElse(Spend.ZERO);
            if (admitted == 0) return new Admission(false, userId, List.of(), 0, now.costUsd(), now.unpricedTurns());
            for (String key : keys) {
                if (!key.equals(limitPeriodKey)) tx.update(upsert, userId, key, provisionalUsd, 0);
            }
            double before = Math.max(0, now.costUsd() - provisionalUsd);
            return new Admission(true, userId, keys, provisionalUsd, before, now.unpricedTurns());
        });
    }

    @Override
    public void settle(Admission admission, double actualUsd, int unpricedTurns) {
        if (!admission.admitted()) return;
        String upsert = upsert();
        double delta = actualUsd - admission.provisionalUsd();
        db.run(tx -> {
            for (String key : admission.periodKeys()) {
                int n = tx.update("UPDATE user_spend SET cost_usd = cost_usd + ?, unpriced_turns = unpriced_turns + ? "
                        + "WHERE user_id = ? AND period_key = ?", delta, unpricedTurns, admission.userId(), key);
                // an admin reset removed the entry (and the provisional amount with it): the real cost starts it again
                if (n == 0) tx.update(upsert, admission.userId(), key, actualUsd, unpricedTurns);
            }
        });
    }

    @Override
    public void release(Admission admission) {
        if (!admission.admitted()) return;
        db.run(tx -> {
            for (String key : admission.periodKeys()) {
                tx.update("UPDATE user_spend SET cost_usd = cost_usd - ? WHERE user_id = ? AND period_key = ?",
                        admission.provisionalUsd(), admission.userId(), key);
            }
        });
    }

    @Override
    public void add(String userId, double costUsd, int unpricedTurns) {
        String upsert = upsert();
        List<String> keys = keys();
        db.run(tx -> {
            for (String key : keys) tx.update(upsert, userId, key, costUsd, unpricedTurns);
        });
    }

    @Override
    public Spend get(String userId, String periodKey) {
        return db.tx(tx -> tx.one("SELECT cost_usd, unpriced_turns FROM user_spend WHERE user_id = ? AND period_key = ?",
                rs -> new Spend(Math.max(0, rs.getDouble(1)), rs.getInt(2)), userId, periodKey)).orElse(Spend.ZERO);
    }

    @Override
    public Map<String, Spend> list(String periodKey) {
        Map<String, Spend> out = new LinkedHashMap<>();
        db.tx(tx -> tx.query("SELECT user_id, cost_usd, unpriced_turns FROM user_spend WHERE period_key = ? "
                        + "ORDER BY user_id",
                rs -> Map.entry(rs.getString(1), new Spend(Math.max(0, rs.getDouble(2)), rs.getInt(3))),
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
