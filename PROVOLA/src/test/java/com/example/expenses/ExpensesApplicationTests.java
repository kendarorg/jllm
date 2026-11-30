package com.example.expenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.example.expenses.model.AppUser;
import com.example.expenses.model.Category;
import com.example.expenses.model.Tx;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.StatsService;
import com.example.expenses.service.TransactionService;
import com.example.expenses.service.UserService;

@SpringBootTest(properties = "spring.datasource.url=jdbc:sqlite:target/test-expenses.db?foreign_keys=on")
@AutoConfigureMockMvc
class ExpensesApplicationTests {

    @Autowired MockMvc mvc;
    @Autowired UserService users;
    @Autowired CategoryService categories;
    @Autowired TransactionService transactions;
    @Autowired StatsService stats;

    private String newUsername() {
        return "u" + UUID.randomUUID().toString().substring(0, 8);
    }

    private Category find(List<Category> flat, String name) {
        return flat.stream().filter(c -> c.name.equals(name)).findFirst().get();
    }

    @Test
    void protectedPagesRedirectToLogin() throws Exception {
        mvc.perform(get("/")).andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/login")).andExpect(status().isOk());
    }

    @Test
    void registrationValidatesAndSeedsCategories() {
        String name = newUsername();
        long id = users.register(name, "secret1", "secret1");
        assertTrue(categories.flat(id).size() > 10);
        assertThrows(IllegalArgumentException.class, () -> users.register(name, "secret1", "secret1"));
        assertThrows(IllegalArgumentException.class, () -> users.register(newUsername(), "123", "123"));
        assertThrows(IllegalArgumentException.class, () -> users.register(newUsername(), "secret1", "other12"));
    }

    @Test
    void totalsRollUpAndUsersAreIsolated() {
        long a = users.register(newUsername(), "secret1", "secret1");
        long b = users.register(newUsername(), "secret1", "secret1");
        List<Category> flat = categories.flat(a);
        Category groceries = find(flat, "Groceries");
        Category restaurants = find(flat, "Restaurants");
        Category salary = find(flat, "Salary");
        String today = LocalDate.now().toString();

        transactions.save(a, null, groceries.id, today, "10.50", "milk");
        transactions.save(a, null, restaurants.id, today, "20,25", null);
        transactions.save(a, null, salary.id, today, "1000", "pay");

        Category food = find(categories.flat(a), "Food");
        assertEquals(3075, food.total);
        assertEquals(1050, find(categories.flat(a), "Groceries").total);

        assertEquals(3075L, stats.summary(a, LocalDate.now().minusDays(1), LocalDate.now()).get("expense"));
        assertEquals(100000L, stats.summary(a, LocalDate.now().minusDays(1), LocalDate.now()).get("income"));
        assertEquals(2, stats.byCategory(a, "EXPENSE", LocalDate.now(), LocalDate.now(), food.id).size());
        assertEquals(0L, stats.summary(b, LocalDate.now().minusDays(1), LocalDate.now()).get("expense"));

        // user b cannot use user a's category
        assertThrows(IllegalArgumentException.class,
                () -> transactions.save(b, null, groceries.id, today, "1", null));

        List<Tx> found = transactions.search(a, LocalDate.now(), LocalDate.now(), null, food.id);
        assertEquals(2, found.size());
        assertEquals("Food > Restaurants", found.get(0).categoryPath);

        // category with transactions can't be deleted
        assertThrows(IllegalArgumentException.class, () -> categories.delete(a, food.id));
        found.forEach(t -> transactions.delete(a, t.id));
        categories.delete(a, food.id);
        assertTrue(categories.flat(a).stream().noneMatch(c -> c.name.equals("Groceries")));
    }

    @Test
    void invalidAmountsAreRejected() {
        long a = users.register(newUsername(), "secret1", "secret1");
        long cat = categories.flat(a).get(0).id;
        String today = LocalDate.now().toString();
        for (String bad : new String[] {"0", "-5", "abc", "1.234", ""}) {
            assertThrows(IllegalArgumentException.class, () -> transactions.save(a, null, cat, today, bad, null));
        }
        assertThrows(IllegalArgumentException.class, () -> transactions.save(a, null, cat, "2024-13-45", "1", null));
    }

    @Test
    void pagesRenderForLoggedInUser() throws Exception {
        String name = newUsername();
        users.register(name, "secret1", "secret1");
        AppUser u = (AppUser) users.loadUserByUsername(name);

        mvc.perform(get("/").with(user(u))).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Category tree")));
        mvc.perform(get("/categories").with(user(u))).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Groceries")));
        mvc.perform(get("/transactions").with(user(u))).andExpect(status().isOk());
        mvc.perform(get("/transactions/new").with(user(u))).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Groceries")));
        mvc.perform(get("/api/stats/monthly").with(user(u))).andExpect(status().isOk())
                .andExpect(jsonPath("$.labels").isArray());
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE").with(user(u)))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isArray());

        long cat = categories.flat(u.getId()).get(0).id;
        mvc.perform(post("/transactions/save").with(user(u)).with(csrf())
                .param("categoryId", String.valueOf(cat)).param("date", LocalDate.now().toString())
                .param("amount", "12.34").param("description", "test"))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/transactions"));
        mvc.perform(get("/transactions").with(user(u)))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("12.34")));
        mvc.perform(post("/transactions/save").with(user(u))).andExpect(status().isForbidden()); // CSRF
    }
}
