package com.example.expenses.integration;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.example.expenses.model.AppUser;
import com.example.expenses.model.Category;
import com.example.expenses.model.Tx;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.TransactionService;
import com.example.expenses.service.UserService;

@SpringBootTest(properties = "spring.datasource.url=jdbc:sqlite:target/it-iso.db?foreign_keys=on")
@AutoConfigureMockMvc
class DataIsolationTest {

    private static final LocalDate FROM = LocalDate.of(2000, 1, 1);
    private static final LocalDate TO = LocalDate.of(2100, 12, 31);

    @Autowired MockMvc mvc;
    @Autowired UserService users;
    @Autowired CategoryService categories;
    @Autowired TransactionService transactions;

    private AppUser a;
    private AppUser b;
    private String secretCategory;
    private String secretDescription;
    private long aCategoryId;
    private long aTxId;

    private static String unique(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private AppUser newUser() {
        String name = unique("it");
        users.register(name, "secret1", "secret1");
        return (AppUser) users.loadUserByUsername(name);
    }

    /** Fresh users per test: A owns a private category with one transaction, B owns nothing custom. */
    @BeforeEach
    void setUp() {
        a = newUser();
        b = newUser();
        secretCategory = unique("SecretCat");
        secretDescription = unique("secretdesc");
        aCategoryId = categories.add(a.getId(), null, secretCategory, "EXPENSE");
        transactions.save(a.getId(), null, aCategoryId, "2023-05-05", "123.45", secretDescription);
        aTxId = transactions.search(a.getId(), FROM, TO, null, null).get(0).id;
    }

    @Test
    void ownerCanSeeOwnData() throws Exception {
        mvc.perform(get("/transactions/" + aTxId + "/edit").with(user(a)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(secretDescription)));
        mvc.perform(get("/categories").with(user(a)))
                .andExpect(content().string(containsString(secretCategory)));
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31").with(user(a)))
                .andExpect(content().string(containsString(secretDescription)));
    }

    @Test
    void otherUserGets404OnEditUrl() throws Exception {
        mvc.perform(get("/transactions/" + aTxId + "/edit").with(user(b)))
                .andExpect(status().isNotFound());
    }

    @Test
    void otherUserCannotDeleteTransaction() throws Exception {
        mvc.perform(post("/transactions/" + aTxId + "/delete").with(user(b)).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/transactions"));

        Tx still = transactions.get(a.getId(), aTxId);
        assertNotNull(still);
        assertEquals(12345, still.amountCents);
        assertEquals(secretDescription, still.description);
    }

    @Test
    void otherUserCannotPostTransactionWithForeignCategory() throws Exception {
        mvc.perform(post("/transactions/save").with(user(b)).with(csrf())
                .param("categoryId", String.valueOf(aCategoryId)).param("date", "2023-05-06")
                .param("amount", "1").param("description", "intruder"))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(model().attribute("error", "Choose a category"));

        assertTrue(transactions.search(b.getId(), FROM, TO, null, null).isEmpty());
        assertEquals(1, transactions.search(a.getId(), FROM, TO, null, null).size());
    }

    @Test
    void otherUserCannotUpdateForeignTransaction() throws Exception {
        long bCategory = categories.flat(b.getId()).get(0).id;
        mvc.perform(post("/transactions/save").with(user(b)).with(csrf())
                .param("id", String.valueOf(aTxId)).param("categoryId", String.valueOf(bCategory))
                .param("date", "2024-01-01").param("amount", "999").param("description", "hijacked"))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(model().attribute("error", "Transaction not found"));

        Tx still = transactions.get(a.getId(), aTxId);
        assertEquals(12345, still.amountCents);
        assertEquals(secretDescription, still.description);
        assertEquals("2023-05-05", still.date);
        assertEquals(aCategoryId, still.categoryId);
        assertTrue(transactions.search(b.getId(), FROM, TO, null, null).isEmpty());
    }

    @Test
    void otherUsersPagesDoNotShowForeignData() throws Exception {
        mvc.perform(get("/categories").with(user(b)))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString(secretCategory))))
                .andExpect(content().string(containsString("Groceries")));

        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31").with(user(b)))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString(secretDescription))))
                .andExpect(content().string(not(containsString(secretCategory))))
                .andExpect(content().string(not(containsString("123.45"))))
                .andExpect(content().string(containsString("No transactions match the filter.")));

        mvc.perform(get("/transactions/new").with(user(b)))
                .andExpect(content().string(not(containsString(secretCategory))));

        mvc.perform(get("/").param("from", "2023-01-01").param("to", "2023-12-31").with(user(b)))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString(secretCategory))))
                .andExpect(content().string(not(containsString("123.45"))));
    }

    @Test
    void foreignCategoryFilterReturnsNothing() throws Exception {
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31")
                .param("categoryId", String.valueOf(aCategoryId)).with(user(b)))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString(secretDescription))))
                .andExpect(content().string(containsString("No transactions match the filter.")));
    }

    @Test
    void otherUserCannotRenameForeignCategory() throws Exception {
        mvc.perform(post("/categories/" + aCategoryId + "/rename").with(user(b)).with(csrf())
                .param("name", "Hacked"))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category not found"));
        assertTrue(categories.flat(a.getId()).stream().anyMatch(c -> c.name.equals(secretCategory)));
        assertTrue(categories.flat(b.getId()).stream().noneMatch(c -> c.name.equals("Hacked")));
    }

    @Test
    void otherUserCannotDeleteForeignCategory() throws Exception {
        long emptyCat = categories.add(a.getId(), null, unique("EmptyCat"), "EXPENSE");
        mvc.perform(post("/categories/" + emptyCat + "/delete").with(user(b)).with(csrf()))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category not found"));
        assertTrue(categories.flat(a.getId()).stream().anyMatch(c -> c.id == emptyCat));
    }

    @Test
    void otherUserCannotAddChildUnderForeignCategory() throws Exception {
        mvc.perform(post("/categories").with(user(b)).with(csrf())
                .param("name", "Sneaky").param("type", "EXPENSE").param("parentId", String.valueOf(aCategoryId)))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Parent category not found"));
        assertTrue(categories.flat(a.getId()).stream().noneMatch(c -> c.name.equals("Sneaky")));
        assertTrue(categories.flat(b.getId()).stream().noneMatch(c -> c.name.equals("Sneaky")));
    }

    @Test
    void categoryNamesCanRepeatAcrossUsersWithoutLeaking() throws Exception {
        // both users have the seeded "Food" tree; money booked by A on it is invisible to B
        Category aGroceries = categories.flat(a.getId()).stream().filter(c -> c.name.equals("Groceries"))
                .findFirst().get();
        Category bGroceries = categories.flat(b.getId()).stream().filter(c -> c.name.equals("Groceries"))
                .findFirst().get();
        assertTrue(aGroceries.id != bGroceries.id);
        transactions.save(a.getId(), null, aGroceries.id, "2023-05-06", "50", null);

        assertEquals(0, categories.flat(b.getId()).stream().mapToLong(c -> c.own).sum());
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE")
                .param("from", "2023-01-01").param("to", "2023-12-31").with(user(b)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE")
                .param("from", "2023-01-01").param("to", "2023-12-31").with(user(a)))
                .andExpect(jsonPath("$", hasSize(2))); // Food (50.00) and the secret category (123.45)
    }

    @Test
    void statsApiDoesNotLeakForeignData() throws Exception {
        mvc.perform(get("/api/stats/monthly").param("from", "2023-05-01").param("to", "2023-05-31").with(user(b)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.labels[0]").value("2023-05"))
                .andExpect(jsonPath("$.expense[0]").value(0.0))
                .andExpect(jsonPath("$.income[0]").value(0.0));
        mvc.perform(get("/api/stats/monthly").param("from", "2023-05-01").param("to", "2023-05-31").with(user(a)))
                .andExpect(jsonPath("$.expense[0]").value(123.45));
        // drilling into a foreign parent id yields no slices
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE").param("parentId", String.valueOf(aCategoryId))
                .param("from", "2023-01-01").param("to", "2023-12-31").with(user(b)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }
}
