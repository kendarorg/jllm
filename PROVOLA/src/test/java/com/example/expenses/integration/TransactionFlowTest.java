package com.example.expenses.integration;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.example.expenses.model.AppUser;
import com.example.expenses.model.Tx;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.TransactionService;
import com.example.expenses.service.UserService;

@SpringBootTest(properties = "spring.datasource.url=jdbc:sqlite:target/it-tx.db?foreign_keys=on")
@AutoConfigureMockMvc
class TransactionFlowTest {

    private static final LocalDate WIDE_FROM = LocalDate.of(2000, 1, 1);
    private static final LocalDate WIDE_TO = LocalDate.of(2100, 12, 31);

    @Autowired MockMvc mvc;
    @Autowired UserService users;
    @Autowired CategoryService categories;
    @Autowired TransactionService transactions;

    private AppUser newUser() {
        String name = "it" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        users.register(name, "secret1", "secret1");
        return (AppUser) users.loadUserByUsername(name);
    }

    private static String unique(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private long catId(AppUser u, String name) {
        return categories.flat(u.getId()).stream().filter(c -> c.name.equals(name)).findFirst().get().id;
    }

    private List<Tx> all(AppUser u) {
        return transactions.search(u.getId(), WIDE_FROM, WIDE_TO, null, null);
    }

    private Tx byDescription(AppUser u, String description) {
        return all(u).stream().filter(t -> description.equals(t.description)).findFirst().orElse(null);
    }

    private MockHttpServletRequestBuilder save(AppUser u, Long id, Long categoryId, String date, String amount,
            String description) {
        MockHttpServletRequestBuilder b = post("/transactions/save").with(user(u)).with(csrf())
                .param("date", date).param("amount", amount).param("description", description);
        if (id != null) {
            b.param("id", String.valueOf(id));
        }
        if (categoryId != null) {
            b.param("categoryId", String.valueOf(categoryId));
        }
        return b;
    }

    @Test
    void createdTransactionAppearsInList() throws Exception {
        AppUser u = newUser();
        String desc = unique("lunch");
        String today = LocalDate.now().toString();

        mvc.perform(get("/transactions/new").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(content().string(containsString("New transaction")));

        mvc.perform(save(u, null, catId(u, "Groceries"), today, "12,34", desc))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/transactions"));

        Tx stored = byDescription(u, desc);
        assertNotNull(stored);
        assertEquals(1234, stored.amountCents);
        assertEquals(today, stored.date);
        assertEquals("EXPENSE", stored.type);

        mvc.perform(get("/transactions").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(view().name("transactions"))
                .andExpect(content().string(containsString(desc)))
                .andExpect(content().string(containsString("Food &gt; Groceries")))
                .andExpect(content().string(containsString("-12.34")));
    }

    @Test
    void incomeIsShownWithPlusSign() throws Exception {
        AppUser u = newUser();
        String desc = unique("pay");
        mvc.perform(save(u, null, catId(u, "Salary"), LocalDate.now().toString(), "2500.5", desc))
                .andExpect(redirectedUrl("/transactions"));
        mvc.perform(get("/transactions").with(user(u)))
                .andExpect(content().string(containsString("+2,500.50")))
                .andExpect(content().string(containsString(desc)));
    }

    @Test
    void editTransactionUpdatesIt() throws Exception {
        AppUser u = newUser();
        String desc = unique("before");
        mvc.perform(save(u, null, catId(u, "Groceries"), "2023-05-10", "12.50", desc))
                .andExpect(redirectedUrl("/transactions"));
        Tx tx = byDescription(u, desc);
        assertNotNull(tx);

        // the edit form is pre-filled
        mvc.perform(get("/transactions/" + tx.id + "/edit").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(content().string(containsString("Edit transaction")))
                .andExpect(content().string(containsString("12.50")))
                .andExpect(content().string(containsString("2023-05-10")))
                .andExpect(content().string(containsString(desc)));

        String newDesc = unique("after");
        mvc.perform(save(u, tx.id, catId(u, "Salary"), "2023-06-01", "99.99", newDesc))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/transactions"));

        Tx changed = transactions.get(u.getId(), tx.id);
        assertEquals(newDesc, changed.description);
        assertEquals(9999, changed.amountCents);
        assertEquals("2023-06-01", changed.date);
        assertEquals("INCOME", changed.type);
        assertEquals(1, all(u).size());

        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(content().string(containsString(newDesc)))
                .andExpect(content().string(not(containsString(desc))));
    }

    @Test
    void editingMissingTransactionGives404() throws Exception {
        AppUser u = newUser();
        mvc.perform(get("/transactions/999999999/edit").with(user(u))).andExpect(status().isNotFound());
        // saving with an unknown id is reported on the form, nothing is created
        mvc.perform(save(u, 999999999L, catId(u, "Groceries"), "2023-01-01", "5", "ghost"))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(model().attribute("error", "Transaction not found"));
        assertEquals(0, all(u).size());
    }

    @Test
    void deleteRemovesTransaction() throws Exception {
        AppUser u = newUser();
        String keep = unique("keep");
        String drop = unique("drop");
        long cat = catId(u, "Groceries");
        mvc.perform(save(u, null, cat, "2023-02-01", "1", keep));
        mvc.perform(save(u, null, cat, "2023-02-02", "2", drop));
        Tx toDelete = byDescription(u, drop);

        mvc.perform(post("/transactions/" + toDelete.id + "/delete").with(user(u)).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/transactions"));

        assertNull(transactions.get(u.getId(), toDelete.id));
        assertNotNull(byDescription(u, keep));
        mvc.perform(get("/transactions/" + toDelete.id + "/edit").with(user(u))).andExpect(status().isNotFound());
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(content().string(containsString(keep)))
                .andExpect(content().string(not(containsString(drop))));
    }

    @Test
    void deletingUnknownTransactionIsHarmless() throws Exception {
        AppUser u = newUser();
        mvc.perform(post("/transactions/999999999/delete").with(user(u)).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/transactions"));
    }

    @Test
    void invalidInputReRendersFormWithError() throws Exception {
        AppUser u = newUser();
        long cat = catId(u, "Groceries");
        String desc = unique("bad");
        String[][] cases = {
                {"abc", "2023-01-01", "Invalid amount"},
                {"", "2023-01-01", "Invalid amount"},
                {"0", "2023-01-01", "Amount must be greater than zero"},
                {"-5", "2023-01-01", "Amount must be greater than zero"},
                {"1.234", "2023-01-01", "Amount can have at most 2 decimal places"},
                {"1000000000", "2023-01-01", "Amount is too large"},
                {"5", "2023-13-45", "Invalid date"},
                {"5", "", "Invalid date"},
                {"5", "yesterday", "Invalid date"},
        };
        for (String[] c : cases) {
            mvc.perform(save(u, null, cat, c[1], c[0], desc))
                    .andExpect(status().isOk())
                    .andExpect(view().name("transaction-form"))
                    .andExpect(model().attribute("error", c[2]))
                    .andExpect(content().string(containsString(c[2])))
                    // what the user typed is kept
                    .andExpect(content().string(containsString(desc)));
        }
        assertEquals(0, all(u).size());
    }

    @Test
    void missingCategoryIsRejected() throws Exception {
        AppUser u = newUser();
        mvc.perform(save(u, null, null, "2023-01-01", "5", "nocat"))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(model().attribute("error", "Choose a category"));
        mvc.perform(save(u, null, 999999999L, "2023-01-01", "5", "nocat"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("error", "Choose a category"));
        assertEquals(0, all(u).size());
    }

    @Test
    void tooLongDescriptionIsRejected() throws Exception {
        AppUser u = newUser();
        mvc.perform(save(u, null, catId(u, "Groceries"), "2023-01-01", "5", "x".repeat(201)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("error", "Description is too long (max 200 characters)"));
        assertEquals(0, all(u).size());
    }

    @Test
    void invalidEditKeepsOriginal() throws Exception {
        AppUser u = newUser();
        String desc = unique("orig");
        mvc.perform(save(u, null, catId(u, "Groceries"), "2023-05-10", "7.00", desc));
        Tx tx = byDescription(u, desc);

        mvc.perform(save(u, tx.id, tx.categoryId, "2023-05-10", "oops", "changed"))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(model().attribute("error", "Invalid amount"))
                .andExpect(content().string(containsString("Edit transaction")));

        Tx after = transactions.get(u.getId(), tx.id);
        assertEquals(700, after.amountCents);
        assertEquals(desc, after.description);
    }

    @Test
    void filtersByTypeCategoryAndDateRange() throws Exception {
        AppUser u = newUser();
        long groceries = catId(u, "Groceries");
        long restaurants = catId(u, "Restaurants");
        long salary = catId(u, "Salary");
        String d1 = unique("groc");
        String d2 = unique("rest");
        String d3 = unique("sal");
        mvc.perform(save(u, null, groceries, "2023-03-10", "10.00", d1)).andExpect(redirectedUrl("/transactions"));
        mvc.perform(save(u, null, restaurants, "2023-03-20", "20.00", d2)).andExpect(redirectedUrl("/transactions"));
        mvc.perform(save(u, null, salary, "2023-04-05", "500.00", d3)).andExpect(redirectedUrl("/transactions"));

        // no filter except the year
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(content().string(containsString(d1)))
                .andExpect(content().string(containsString(d2)))
                .andExpect(content().string(containsString(d3)))
                .andExpect(model().attribute("income", 50000L))
                .andExpect(model().attribute("expense", 3000L));

        // type
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31")
                .param("type", "INCOME").with(user(u)))
                .andExpect(content().string(containsString(d3)))
                .andExpect(content().string(not(containsString(d1))))
                .andExpect(content().string(not(containsString(d2))))
                .andExpect(model().attribute("type", "INCOME"));
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31")
                .param("type", "EXPENSE").with(user(u)))
                .andExpect(content().string(containsString(d1)))
                .andExpect(content().string(containsString(d2)))
                .andExpect(content().string(not(containsString(d3))));
        // unknown type is ignored
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31")
                .param("type", "BOGUS").with(user(u)))
                .andExpect(content().string(containsString(d1)))
                .andExpect(content().string(containsString(d3)));

        // category: a parent includes its sub-categories, a leaf only itself
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31")
                .param("categoryId", String.valueOf(catId(u, "Food"))).with(user(u)))
                .andExpect(content().string(containsString(d1)))
                .andExpect(content().string(containsString(d2)))
                .andExpect(content().string(not(containsString(d3))));
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31")
                .param("categoryId", String.valueOf(groceries)).with(user(u)))
                .andExpect(content().string(containsString(d1)))
                .andExpect(content().string(not(containsString(d2))))
                .andExpect(content().string(not(containsString(d3))));

        // category + conflicting type gives nothing
        mvc.perform(get("/transactions").param("from", "2023-01-01").param("to", "2023-12-31")
                .param("categoryId", String.valueOf(groceries)).param("type", "INCOME").with(user(u)))
                .andExpect(content().string(containsString("No transactions match the filter.")));

        // date range (inclusive bounds)
        mvc.perform(get("/transactions").param("from", "2023-03-15").param("to", "2023-03-31").with(user(u)))
                .andExpect(content().string(not(containsString(d1))))
                .andExpect(content().string(containsString(d2)))
                .andExpect(content().string(not(containsString(d3))));
        mvc.perform(get("/transactions").param("from", "2023-03-10").param("to", "2023-03-10").with(user(u)))
                .andExpect(content().string(containsString(d1)))
                .andExpect(content().string(not(containsString(d2))));
        mvc.perform(get("/transactions").param("from", "2023-03-20").param("to", "2023-04-05").with(user(u)))
                .andExpect(content().string(not(containsString(d1))))
                .andExpect(content().string(containsString(d2)))
                .andExpect(content().string(containsString(d3)));
        // reversed bounds are swapped
        mvc.perform(get("/transactions").param("from", "2023-03-31").param("to", "2023-03-15").with(user(u)))
                .andExpect(content().string(containsString(d2)))
                .andExpect(content().string(not(containsString(d1))));
        // empty period
        mvc.perform(get("/transactions").param("from", "2022-01-01").param("to", "2022-12-31").with(user(u)))
                .andExpect(content().string(containsString("No transactions match the filter.")));
    }

    @Test
    void defaultPeriodIsCurrentYearUpToToday() throws Exception {
        AppUser u = newUser();
        String today = unique("today");
        String lastYear = unique("lastyear");
        long cat = catId(u, "Groceries");
        mvc.perform(save(u, null, cat, LocalDate.now().toString(), "3", today));
        mvc.perform(save(u, null, cat, LocalDate.now().minusYears(1).toString(), "4", lastYear));

        mvc.perform(get("/transactions").with(user(u)))
                .andExpect(content().string(containsString(today)))
                .andExpect(content().string(not(containsString(lastYear))));
    }
}
