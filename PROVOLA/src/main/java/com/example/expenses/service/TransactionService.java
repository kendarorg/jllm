package com.example.expenses.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.example.expenses.model.Category;
import com.example.expenses.model.Tx;
import com.example.expenses.repo.CategoryRepository;
import com.example.expenses.repo.TransactionRepository;

@Service
public class TransactionService {

    private final TransactionRepository transactions;
    private final CategoryRepository categories;
    private final CategoryService categoryService;

    public TransactionService(TransactionRepository transactions, CategoryRepository categories,
            CategoryService categoryService) {
        this.transactions = transactions;
        this.categories = categories;
        this.categoryService = categoryService;
    }

    /** Transactions in the period, newest first; category filter includes sub-categories. */
    public List<Tx> search(long userId, LocalDate from, LocalDate to, String type, Long categoryId) {
        Set<Long> ids = categoryId == null ? null : categoryService.subtreeIds(userId, categoryId);
        List<Tx> list = transactions.search(userId, from.toString(), to.toString(), type, ids);
        Map<Long, String> paths = new HashMap<>();
        for (Category c : categoryService.flat(userId)) {
            paths.put(c.id, c.path);
        }
        for (Tx t : list) {
            t.categoryPath = paths.getOrDefault(t.categoryId, t.categoryName);
        }
        return list;
    }

    public Tx get(long userId, long id) {
        return transactions.find(userId, id).orElse(null);
    }

    /** Creates (id == null) or updates a transaction after validating the raw form input. */
    public void save(long userId, Long id, Long categoryId, String date, String amount, String description) {
        if (categoryId == null || !categories.find(userId, categoryId).isPresent()) {
            throw new IllegalArgumentException("Choose a category");
        }
        LocalDate day;
        try {
            day = LocalDate.parse(date == null ? "" : date.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid date");
        }
        long cents = parseAmount(amount);
        String desc = description == null ? null : description.trim();
        if (desc != null && desc.length() > 200) {
            throw new IllegalArgumentException("Description is too long (max 200 characters)");
        }
        if (desc != null && desc.isEmpty()) {
            desc = null;
        }
        if (id == null) {
            transactions.insert(userId, categoryId, day.toString(), cents, desc);
        } else if (transactions.update(userId, id, categoryId, day.toString(), cents, desc) == 0) {
            throw new IllegalArgumentException("Transaction not found");
        }
    }

    public void delete(long userId, long id) {
        transactions.delete(userId, id);
    }

    static long parseAmount(String text) {
        BigDecimal value;
        try {
            value = new BigDecimal((text == null ? "" : text.trim()).replace(',', '.'));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid amount");
        }
        if (value.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw new IllegalArgumentException("Amount can have at most 2 decimal places");
        }
        if (value.compareTo(new BigDecimal("1000000000")) >= 0) {
            throw new IllegalArgumentException("Amount is too large");
        }
        return value.movePointRight(2).longValueExact();
    }
}
