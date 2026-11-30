package com.example.expenses.web;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import com.example.expenses.model.AppUser;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.StatsService;

@Controller
public class DashboardController {

    private final StatsService stats;
    private final CategoryService categories;

    public DashboardController(StatsService stats, CategoryService categories) {
        this.stats = stats;
        this.categories = categories;
    }

    @GetMapping("/")
    public String dashboard(@AuthenticationPrincipal AppUser user,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            Model model) {
        Period p = new Period(from, to);
        model.addAttribute("period", p);
        model.addAttribute("presets", Period.presets());
        model.addAttribute("summary", stats.summary(user.getId(), p.getFrom(), p.getTo()));
        model.addAttribute("tree", categories.tree(user.getId(), p.getFrom().toString(), p.getTo().toString()));
        model.addAttribute("active", "dashboard");
        return "dashboard";
    }

    @GetMapping("/api/stats/by-category")
    @ResponseBody
    public List<Map<String, Object>> byCategory(@AuthenticationPrincipal AppUser user,
            @RequestParam String type,
            @RequestParam(required = false) Long parentId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        Period p = new Period(from, to);
        return stats.byCategory(user.getId(), type, p.getFrom(), p.getTo(), parentId);
    }

    @GetMapping("/api/stats/monthly")
    @ResponseBody
    public Map<String, Object> monthly(@AuthenticationPrincipal AppUser user,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        Period p = new Period(from, to);
        return stats.monthly(user.getId(), p.getFrom(), p.getTo());
    }
}
