package com.example.expenses.web;

import java.time.LocalDate;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

import com.example.expenses.config.Fmt;
import com.example.expenses.model.AppUser;
import com.example.expenses.model.Tx;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.TransactionService;

@Controller
public class TransactionController {

    /** Form backing object for the create/edit page. */
    public static class TxForm {
        private Long id;
        private Long categoryId;
        private String date = LocalDate.now().toString();
        private String amount;
        private String description;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public Long getCategoryId() {
            return categoryId;
        }

        public void setCategoryId(Long categoryId) {
            this.categoryId = categoryId;
        }

        public String getDate() {
            return date;
        }

        public void setDate(String date) {
            this.date = date;
        }

        public String getAmount() {
            return amount;
        }

        public void setAmount(String amount) {
            this.amount = amount;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }
    }

    private final TransactionService service;
    private final CategoryService categories;
    private final Fmt fmt;

    public TransactionController(TransactionService service, CategoryService categories, Fmt fmt) {
        this.service = service;
        this.categories = categories;
        this.fmt = fmt;
    }

    @GetMapping("/transactions")
    public String list(@AuthenticationPrincipal AppUser user,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) Long categoryId,
            Model model) {
        Period p = new Period(from, to);
        String typeFilter = CategoryService.INCOME.equals(type) || CategoryService.EXPENSE.equals(type) ? type : null;
        List<Tx> list = service.search(user.getId(), p.getFrom(), p.getTo(), typeFilter, categoryId);
        long income = 0;
        long expense = 0;
        for (Tx t : list) {
            if (CategoryService.INCOME.equals(t.type)) {
                income += t.amountCents;
            } else {
                expense += t.amountCents;
            }
        }
        model.addAttribute("transactions", list);
        model.addAttribute("income", income);
        model.addAttribute("expense", expense);
        model.addAttribute("period", p);
        model.addAttribute("presets", Period.presets());
        model.addAttribute("type", typeFilter);
        model.addAttribute("categoryId", categoryId);
        model.addAttribute("categoryList", categories.flat(user.getId()));
        model.addAttribute("active", "transactions");
        return "transactions";
    }

    @GetMapping("/transactions/new")
    public String create(@AuthenticationPrincipal AppUser user,
            @RequestParam(required = false) Long categoryId, Model model) {
        TxForm form = new TxForm();
        form.setCategoryId(categoryId);
        return formPage(user, form, model);
    }

    @GetMapping("/transactions/{id}/edit")
    public String edit(@AuthenticationPrincipal AppUser user, @PathVariable long id, Model model) {
        Tx t = service.get(user.getId(), id);
        if (t == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        TxForm form = new TxForm();
        form.setId(t.id);
        form.setCategoryId(t.categoryId);
        form.setDate(t.date);
        form.setAmount(fmt.plain(t.amountCents));
        form.setDescription(t.description);
        return formPage(user, form, model);
    }

    @PostMapping("/transactions/save")
    public String save(@AuthenticationPrincipal AppUser user, TxForm form, Model model) {
        try {
            service.save(user.getId(), form.getId(), form.getCategoryId(), form.getDate(), form.getAmount(),
                    form.getDescription());
        } catch (IllegalArgumentException e) {
            model.addAttribute("error", e.getMessage());
            return formPage(user, form, model);
        }
        return "redirect:/transactions";
    }

    @PostMapping("/transactions/{id}/delete")
    public String delete(@AuthenticationPrincipal AppUser user, @PathVariable long id) {
        service.delete(user.getId(), id);
        return "redirect:/transactions";
    }

    private String formPage(AppUser user, TxForm form, Model model) {
        model.addAttribute("form", form);
        model.addAttribute("categoryList", categories.flat(user.getId()));
        model.addAttribute("active", "transactions");
        return "transaction-form";
    }
}
