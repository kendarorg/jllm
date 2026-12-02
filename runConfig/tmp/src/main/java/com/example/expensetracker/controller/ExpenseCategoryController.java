package com.example.expensetracker.controller;

import com.example.expensetracker.model.ExpenseCategory;
import com.example.expensetracker.service.ExpenseCategoryService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/categories")
public class ExpenseCategoryController {
    private final ExpenseCategoryService service;

    public ExpenseCategoryController(ExpenseCategoryService service) {
        this.service = service;
    }

    @GetMapping
    public List<ExpenseCategory> getRootCategories() {
        return service.getRootCategories();
    }

    @PostMapping
    public ResponseEntity<ExpenseCategory> createCategory(@RequestBody Map<String, Object> body) {
        String name = (String) body.get("name");
        Long parentId = body.containsKey("parentId") ? Long.parseLong(body.get("parentId").toString()) : null;
        ExpenseCategory category = service.createCategory(name, parentId);
        return ResponseEntity.ok(category);
    }
}