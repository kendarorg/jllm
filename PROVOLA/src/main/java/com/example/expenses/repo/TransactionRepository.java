package com.example.expenses.repo;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import com.example.expenses.model.Tx;

@Repository
public class TransactionRepository {

    private static final String SELECT = "SELECT t.id, t.category_id, c.name AS cat_name, c.type, t.date, "
            + "t.amount_cents, t.description FROM transactions t JOIN categories c ON c.id = t.category_id ";

    private static final RowMapper<Tx> MAPPER = (rs, i) -> {
        Tx t = new Tx();
        t.id = rs.getLong("id");
        t.categoryId = rs.getLong("category_id");
        t.categoryName = rs.getString("cat_name");
        t.type = rs.getString("type");
        t.date = rs.getString("date");
        t.amountCents = rs.getLong("amount_cents");
        t.description = rs.getString("description");
        return t;
    };

    private final JdbcTemplate jdbc;

    public TransactionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param type        INCOME / EXPENSE or null for both
     * @param categoryIds restrict to these categories, or null for all
     */
    public List<Tx> search(long userId, String from, String to, String type, Collection<Long> categoryIds) {
        StringBuilder sql = new StringBuilder(SELECT).append("WHERE t.user_id = ? AND t.date >= ? AND t.date <= ? ");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.add(from);
        args.add(to);
        if (type != null) {
            sql.append("AND c.type = ? ");
            args.add(type);
        }
        if (categoryIds != null) {
            if (categoryIds.isEmpty()) {
                return new ArrayList<>();
            }
            sql.append("AND t.category_id IN (");
            boolean first = true;
            for (Long id : categoryIds) {
                sql.append(first ? "?" : ",?");
                first = false;
                args.add(id);
            }
            sql.append(") ");
        }
        sql.append("ORDER BY t.date DESC, t.id DESC");
        return jdbc.query(sql.toString(), MAPPER, args.toArray());
    }

    public Optional<Tx> find(long userId, long id) {
        return jdbc.query(SELECT + "WHERE t.user_id = ? AND t.id = ?", MAPPER, userId, id).stream().findFirst();
    }

    public long insert(long userId, long categoryId, String date, long amountCents, String description) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO transactions(user_id, category_id, date, amount_cents, description) "
                            + "VALUES (?, ?, ?, ?, ?)", Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            ps.setLong(2, categoryId);
            ps.setString(3, date);
            ps.setLong(4, amountCents);
            ps.setString(5, description);
            return ps;
        }, keys);
        return keys.getKey().longValue();
    }

    public int update(long userId, long id, long categoryId, String date, long amountCents, String description) {
        return jdbc.update("UPDATE transactions SET category_id = ?, date = ?, amount_cents = ?, description = ? "
                + "WHERE user_id = ? AND id = ?", categoryId, date, amountCents, description, userId, id);
    }

    public int delete(long userId, long id) {
        return jdbc.update("DELETE FROM transactions WHERE user_id = ? AND id = ?", userId, id);
    }

    public long countInCategories(long userId, Collection<Long> categoryIds) {
        if (categoryIds.isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM transactions WHERE user_id = ? AND category_id IN (");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        boolean first = true;
        for (Long id : categoryIds) {
            sql.append(first ? "?" : ",?");
            first = false;
            args.add(id);
        }
        sql.append(")");
        Long n = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    /** Totals per month ("yyyy-MM") and type: month -> (type -> cents). */
    public Map<String, Map<String, Long>> monthlyTotals(long userId, String from, String to) {
        Map<String, Map<String, Long>> result = new LinkedHashMap<>();
        jdbc.query("SELECT substr(t.date, 1, 7) AS m, c.type AS type, SUM(t.amount_cents) AS s "
                + "FROM transactions t JOIN categories c ON c.id = t.category_id "
                + "WHERE t.user_id = ? AND t.date >= ? AND t.date <= ? GROUP BY m, c.type ORDER BY m",
                rs -> {
                    result.computeIfAbsent(rs.getString("m"), k -> new LinkedHashMap<>())
                            .put(rs.getString("type"), rs.getLong("s"));
                }, userId, from, to);
        return result;
    }
}
