package com.example.expenses.service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.example.expenses.model.Category;
import com.example.expenses.repo.TransactionRepository;

@Service
public class StatsService {

    private final CategoryService categoryService;
    private final TransactionRepository transactions;

    public StatsService(CategoryService categoryService, TransactionRepository transactions) {
        this.categoryService = categoryService;
        this.transactions = transactions;
    }

    /** Grand totals {income, expense, balance} in cents for the period. */
    public Map<String, Long> summary(long userId, LocalDate from, LocalDate to) {
        long income = 0;
        long expense = 0;
        for (Category root : categoryService.tree(userId, from.toString(), to.toString())) {
            if (CategoryService.INCOME.equals(root.type)) {
                income += root.total;
            } else {
                expense += root.total;
            }
        }
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("income", income);
        m.put("expense", expense);
        m.put("balance", income - expense);
        return m;
    }

    /**
     * Slices for a pie chart: children of parentId (or the roots of the given type when parentId is null).
     * Money entered directly on a parent shows up as an extra "(this category)" slice that cannot be drilled into.
     */
    public List<Map<String, Object>> byCategory(long userId, String type, LocalDate from, LocalDate to,
            Long parentId) {
        List<Category> roots = categoryService.tree(userId, from.toString(), to.toString());
        List<Category> level = new ArrayList<>();
        Category parent = null;
        if (parentId == null) {
            for (Category r : roots) {
                if (r.type.equals(type)) {
                    level.add(r);
                }
            }
        } else {
            for (Category c : categoryService.flatten(roots)) {
                if (c.id == parentId) {
                    parent = c;
                    level = c.children;
                    break;
                }
            }
        }
        List<Map<String, Object>> slices = new ArrayList<>();
        if (parent != null && parent.own > 0) {
            slices.add(slice(null, parent.name + " (this category)", parent.own, false));
        }
        for (Category c : level) {
            if (c.total > 0) {
                slices.add(slice(c.id, c.name, c.total, !c.children.isEmpty()));
            }
        }
        return slices;
    }

    private static Map<String, Object> slice(Long id, String label, long cents, boolean drill) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("label", label);
        m.put("value", cents / 100.0);
        m.put("drill", drill);
        return m;
    }

    /** Income and expense per calendar month between from and to (months without data are zero). */
    public Map<String, Object> monthly(long userId, LocalDate from, LocalDate to) {
        Map<String, Map<String, Long>> data = transactions.monthlyTotals(userId, from.toString(), to.toString());
        List<String> labels = new ArrayList<>();
        List<Double> income = new ArrayList<>();
        List<Double> expense = new ArrayList<>();
        YearMonth end = YearMonth.from(to);
        for (YearMonth ym = YearMonth.from(from); !ym.isAfter(end); ym = ym.plusMonths(1)) {
            Map<String, Long> row = data.get(ym.toString());
            labels.add(ym.toString());
            income.add((row == null ? 0L : row.getOrDefault(CategoryService.INCOME, 0L)) / 100.0);
            expense.add((row == null ? 0L : row.getOrDefault(CategoryService.EXPENSE, 0L)) / 100.0);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("labels", labels);
        m.put("income", income);
        m.put("expense", expense);
        return m;
    }
}
