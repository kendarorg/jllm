package com.example.expenses.web;

import java.util.ArrayList;
import java.util.List;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import com.example.expenses.model.AppUser;
import com.example.expenses.model.Category;
import com.example.expenses.service.CategoryService;

@Controller
public class CategoryController {

    private final CategoryService categories;

    public CategoryController(CategoryService categories) {
        this.categories = categories;
    }

    @GetMapping("/categories")
    public String tree(@AuthenticationPrincipal AppUser user, Model model) {
        List<Category> expense = new ArrayList<>();
        List<Category> income = new ArrayList<>();
        for (Category root : categories.tree(user.getId(), null, null)) {
            (CategoryService.INCOME.equals(root.type) ? income : expense).add(root);
        }
        model.addAttribute("expenseTree", expense);
        model.addAttribute("incomeTree", income);
        model.addAttribute("active", "categories");
        return "categories";
    }

    @PostMapping("/categories")
    public String add(@AuthenticationPrincipal AppUser user, @RequestParam String name,
            @RequestParam(required = false) String type, @RequestParam(required = false) Long parentId,
            RedirectAttributes redirect) {
        return run(redirect, () -> categories.add(user.getId(), parentId, name, type));
    }

    @PostMapping("/categories/{id}/rename")
    public String rename(@AuthenticationPrincipal AppUser user, @PathVariable long id,
            @RequestParam String name, RedirectAttributes redirect) {
        return run(redirect, () -> categories.rename(user.getId(), id, name));
    }

    @PostMapping("/categories/{id}/delete")
    public String delete(@AuthenticationPrincipal AppUser user, @PathVariable long id,
            RedirectAttributes redirect) {
        return run(redirect, () -> categories.delete(user.getId(), id));
    }

    private String run(RedirectAttributes redirect, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/categories";
    }
}
