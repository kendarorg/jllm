package com.example.expenses.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.expenses.model.Category;
import com.example.expenses.repo.CategoryRepository;
import com.example.expenses.repo.TransactionRepository;

@Service
public class CategoryService {

    public static final String INCOME = "INCOME";
    public static final String EXPENSE = "EXPENSE";

    static final String MIN_DATE = "0000-01-01";
    static final String MAX_DATE = "9999-12-31";

    private final CategoryRepository categories;
    private final TransactionRepository transactions;

    public CategoryService(CategoryRepository categories, TransactionRepository transactions) {
        this.categories = categories;
        this.transactions = transactions;
    }

    /** Whole forest (INCOME roots first, then EXPENSE roots) with totals for the period; null bounds = unbounded. */
    public List<Category> tree(long userId, String from, String to) {
        List<Category> all = categories.findAll(userId);
        Map<Long, Category> byId = new HashMap<>();
        for (Category c : all) {
            byId.put(c.id, c);
        }
        Map<Long, Long> sums = categories.sumsByCategory(userId, from == null ? MIN_DATE : from,
                to == null ? MAX_DATE : to);
        List<Category> roots = new ArrayList<>();
        for (Category c : all) { // already sorted by name
            c.own = sums.getOrDefault(c.id, 0L);
            Category parent = c.parentId == null ? null : byId.get(c.parentId);
            if (parent == null) {
                roots.add(c);
            } else {
                parent.children.add(c);
            }
        }
        roots.sort(Comparator.comparing((Category c) -> c.type.equals(INCOME) ? 0 : 1));
        for (Category r : roots) {
            finish(r, 0, null);
        }
        return roots;
    }

    private long finish(Category c, int depth, String parentPath) {
        c.depth = depth;
        c.path = parentPath == null ? c.name : parentPath + " > " + c.name;
        long total = c.own;
        for (Category child : c.children) {
            total += finish(child, depth + 1, c.path);
        }
        c.total = total;
        return total;
    }

    /** Depth-first flat list of the forest (for selects and lookups). */
    public List<Category> flatten(List<Category> roots) {
        List<Category> out = new ArrayList<>();
        for (Category r : roots) {
            addFlat(r, out);
        }
        return out;
    }

    private void addFlat(Category c, List<Category> out) {
        out.add(c);
        for (Category child : c.children) {
            addFlat(child, out);
        }
    }

    public List<Category> flat(long userId) {
        return flatten(tree(userId, null, null));
    }

    /** The category id plus all descendant ids. */
    public Set<Long> subtreeIds(long userId, long categoryId) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Category c : flat(userId)) {
            if (c.id == categoryId) {
                collect(c, ids);
                break;
            }
        }
        return ids;
    }

    private void collect(Category c, Set<Long> ids) {
        ids.add(c.id);
        for (Category child : c.children) {
            collect(child, ids);
        }
    }

    @Transactional
    public long add(long userId, Long parentId, String name, String type) {
        name = cleanName(name);
        if (parentId != null) {
            Category parent = categories.find(userId, parentId)
                    .orElseThrow(() -> new IllegalArgumentException("Parent category not found"));
            type = parent.type; // children always share the parent's type
        }
        if (!INCOME.equals(type) && !EXPENSE.equals(type)) {
            throw new IllegalArgumentException("Type must be INCOME or EXPENSE");
        }
        return categories.insert(userId, parentId, name, type);
    }

    public void rename(long userId, long id, String name) {
        if (categories.rename(userId, id, cleanName(name)) == 0) {
            throw new IllegalArgumentException("Category not found");
        }
    }

    @Transactional
    public void delete(long userId, long id) {
        Set<Long> ids = subtreeIds(userId, id);
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("Category not found");
        }
        if (transactions.countInCategories(userId, ids) > 0) {
            throw new IllegalArgumentException(
                    "Category (or one of its subcategories) has transactions; delete or move them first");
        }
        categories.delete(userId, id); // sub-categories are removed by ON DELETE CASCADE
    }

    private static String cleanName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() || n.length() > 60) {
            throw new IllegalArgumentException("Category name must be 1-60 characters");
        }
        return n;
    }

    /** Starter tree for a new user. */
    @Transactional
    public void seedDefaults(long userId) {
        long food = add(userId, null, "Food", EXPENSE);
        add(userId, food, "Groceries", EXPENSE);
        add(userId, food, "Restaurants", EXPENSE);
        long home = add(userId, null, "Housing", EXPENSE);
        add(userId, home, "Rent", EXPENSE);
        add(userId, home, "Utilities", EXPENSE);
        long transport = add(userId, null, "Transport", EXPENSE);
        add(userId, transport, "Fuel", EXPENSE);
        add(userId, transport, "Public transport", EXPENSE);
        add(userId, null, "Health", EXPENSE);
        add(userId, null, "Entertainment", EXPENSE);
        add(userId, null, "Other expenses", EXPENSE);

        long work = add(userId, null, "Work", INCOME);
        add(userId, work, "Salary", INCOME);
        add(userId, work, "Bonus", INCOME);
        long invest = add(userId, null, "Investments", INCOME);
        add(userId, invest, "Dividends", INCOME);
        add(userId, invest, "Interest", INCOME);
        add(userId, null, "Other income", INCOME);
    }
}
