package com.example.expensetracker.service;

import com.example.expensetracker.model.ExpenseCategory;
import com.example.expensetracker.repository.ExpenseCategoryRepository;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class ExpenseCategoryService {
    private final ExpenseCategoryRepository repository;

    public ExpenseCategoryService(ExpenseCategoryRepository repository) {
        this.repository = repository;
    }

    public List<ExpenseCategory> getRootCategories() {
        return repository.findByParentIsNull();
    }

    public ExpenseCategory createCategory(String name, Long parentId) {
        ExpenseCategory category = new ExpenseCategory();
        category.setName(name);
        if (parentId != null) {
            category.setParent(repository.findById(parentId).orElseThrow());
        }
        return repository.save(category);
    }
}