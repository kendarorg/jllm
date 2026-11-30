package com.example.expenses.repo;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import com.example.expenses.model.Category;

@Repository
public class CategoryRepository {

    private static final RowMapper<Category> MAPPER = (rs, i) -> {
        Category c = new Category();
        c.id = rs.getLong("id");
        long parent = rs.getLong("parent_id");
        c.parentId = rs.wasNull() ? null : parent;
        c.name = rs.getString("name");
        c.type = rs.getString("type");
        return c;
    };

    private final JdbcTemplate jdbc;

    public CategoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Category> findAll(long userId) {
        return jdbc.query(
                "SELECT id, parent_id, name, type FROM categories WHERE user_id = ? ORDER BY name COLLATE NOCASE",
                MAPPER, userId);
    }

    public Optional<Category> find(long userId, long id) {
        return jdbc.query("SELECT id, parent_id, name, type FROM categories WHERE user_id = ? AND id = ?",
                MAPPER, userId, id).stream().findFirst();
    }

    public long insert(long userId, Long parentId, String name, String type) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO categories(user_id, parent_id, name, type) VALUES (?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            if (parentId == null) {
                ps.setNull(2, Types.INTEGER);
            } else {
                ps.setLong(2, parentId);
            }
            ps.setString(3, name);
            ps.setString(4, type);
            return ps;
        }, keys);
        return keys.getKey().longValue();
    }

    public int rename(long userId, long id, String name) {
        return jdbc.update("UPDATE categories SET name = ? WHERE user_id = ? AND id = ?", name, userId, id);
    }

    public int delete(long userId, long id) {
        return jdbc.update("DELETE FROM categories WHERE user_id = ? AND id = ?", userId, id);
    }

    /** Sum of amounts per category id within [from, to] (ISO dates, inclusive). */
    public Map<Long, Long> sumsByCategory(long userId, String from, String to) {
        Map<Long, Long> result = new HashMap<>();
        jdbc.query("SELECT category_id, SUM(amount_cents) AS s FROM transactions "
                + "WHERE user_id = ? AND date >= ? AND date <= ? GROUP BY category_id",
                rs -> {
                    result.put(rs.getLong("category_id"), rs.getLong("s"));
                }, userId, from, to);
        return result;
    }
}
