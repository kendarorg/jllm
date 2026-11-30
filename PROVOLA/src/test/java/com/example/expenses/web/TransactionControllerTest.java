package com.example.expenses.web;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import com.example.expenses.config.Fmt;
import com.example.expenses.config.SecurityConfig;
import com.example.expenses.model.AppUser;
import com.example.expenses.model.Category;
import com.example.expenses.model.Tx;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.TransactionService;

@WebMvcTest(TransactionController.class)
@Import({ SecurityConfig.class, Fmt.class })
class TransactionControllerTest {

    private static final AppUser ALICE = new AppUser(1L, "alice", "x");

    @Autowired
    MockMvc mvc;

    @MockBean
    TransactionService service;

    @MockBean
    CategoryService categories;

    @BeforeEach
    void stubServices() {
        Category food = category(10, "Food", "EXPENSE", 0);
        Category groceries = category(11, "Groceries", "EXPENSE", 1);
        food.children.add(groceries);
        Category salary = category(12, "Salary", "INCOME", 0);
        List<Category> flat = new ArrayList<>(Arrays.asList(salary, food, groceries));
        when(categories.flat(anyLong())).thenReturn(flat);
        when(service.search(anyLong(), any(), any(), any(), any())).thenReturn(new ArrayList<>());
    }

    private static Category category(long id, String name, String type, int depth) {
        Category c = new Category();
        c.id = id;
        c.name = name;
        c.type = type;
        c.depth = depth;
        c.path = name;
        return c;
    }

    private static Tx tx(long id, long categoryId, String type, String date, long cents, String description) {
        Tx t = new Tx();
        t.id = id;
        t.categoryId = categoryId;
        t.categoryName = "cat" + categoryId;
        t.categoryPath = "Path " + categoryId;
        t.type = type;
        t.date = date;
        t.amountCents = cents;
        t.description = description;
        return t;
    }

    // ---- security ----

    @Test
    void unauthenticatedRequestsRedirectToLogin() throws Exception {
        mvc.perform(get("/transactions")).andExpect(status().isFound())
                .andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/transactions/new")).andExpect(status().isFound())
                .andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/transactions/5/edit")).andExpect(status().isFound())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    void postsWithoutCsrfAreForbidden() throws Exception {
        mvc.perform(post("/transactions/save").with(user(ALICE))
                .param("categoryId", "10").param("amount", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/transactions/5/delete").with(user(ALICE)))
                .andExpect(status().isForbidden());
        verifyNoMoreInteractions(service);
    }

    // ---- list ----

    @Test
    void listUsesDefaultPeriodAndComputesTotals() throws Exception {
        List<Tx> list = Arrays.asList(
                tx(1, 12, "INCOME", "2024-01-05", 100000, "pay"),
                tx(2, 10, "EXPENSE", "2024-01-06", 2550, "lunch"),
                tx(3, 11, "EXPENSE", "2024-01-07", 450, null));
        when(service.search(anyLong(), any(), any(), any(), any())).thenReturn(list);
        LocalDate today = LocalDate.now();

        mvc.perform(get("/transactions").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(view().name("transactions"))
                .andExpect(model().attribute("income", 100000L))
                .andExpect(model().attribute("expense", 3000L))
                .andExpect(model().attribute("active", "transactions"))
                .andExpect(model().attributeExists("period", "presets", "transactions", "categoryList"))
                .andExpect(content().string(containsString("1,000.00")))
                .andExpect(content().string(containsString("30.00")))
                .andExpect(content().string(containsString("970.00")))
                .andExpect(content().string(containsString("+1,000.00")))
                .andExpect(content().string(containsString("-25.50")))
                .andExpect(content().string(containsString("Path 12")))
                .andExpect(content().string(containsString("lunch")))
                .andExpect(content().string(containsString("/transactions/2/edit")))
                .andExpect(content().string(containsString("/transactions/2/delete")));

        verify(service).search(1L, today.withDayOfYear(1), today, null, null);
    }

    @Test
    void listPassesDatesTypeAndCategoryFilters() throws Exception {
        mvc.perform(get("/transactions").with(user(ALICE))
                .param("from", "2024-03-01").param("to", "2024-03-31")
                .param("type", "INCOME").param("categoryId", "12"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("type", "INCOME"))
                .andExpect(model().attribute("categoryId", 12L));

        verify(service).search(1L, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 31), "INCOME", 12L);
    }

    @Test
    void listAcceptsExpenseType() throws Exception {
        mvc.perform(get("/transactions").with(user(ALICE)).param("type", "EXPENSE"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("type", "EXPENSE"));
        verify(service).search(eq(1L), any(), any(), eq("EXPENSE"), isNull());
    }

    @Test
    void listTreatsInvalidTypeAsNoFilter() throws Exception {
        mvc.perform(get("/transactions").with(user(ALICE)).param("type", "BOGUS"))
                .andExpect(status().isOk())
                .andExpect(model().attributeDoesNotExist("type"));
        verify(service).search(eq(1L), any(), any(), isNull(), isNull());
    }

    @Test
    void listTreatsEmptyAndLowerCaseTypeAsNoFilter() throws Exception {
        mvc.perform(get("/transactions").with(user(ALICE)).param("type", "")).andExpect(status().isOk());
        mvc.perform(get("/transactions").with(user(ALICE)).param("type", "income")).andExpect(status().isOk());
        org.mockito.Mockito.verify(service, org.mockito.Mockito.times(2))
                .search(eq(1L), any(), any(), isNull(), isNull());
    }

    @Test
    void listSwapsReversedDates() throws Exception {
        mvc.perform(get("/transactions").with(user(ALICE))
                .param("from", "2024-06-30").param("to", "2024-06-01"))
                .andExpect(status().isOk());
        verify(service).search(1L, LocalDate.of(2024, 6, 1), LocalDate.of(2024, 6, 30), null, null);
    }

    @Test
    void listShowsEmptyMessage() throws Exception {
        mvc.perform(get("/transactions").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("income", 0L))
                .andExpect(model().attribute("expense", 0L))
                .andExpect(content().string(containsString("No transactions match the filter.")));
    }

    // ---- new / edit ----

    @Test
    void newFormPreselectsCategory() throws Exception {
        mvc.perform(get("/transactions/new").with(user(ALICE)).param("categoryId", "11"))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(model().attributeExists("form", "categoryList"))
                .andExpect(content().string(containsString("New transaction")))
                .andExpect(content().string(containsString("Groceries")))
                .andExpect(content().string(containsString("Salary")));
    }

    @Test
    void newFormDefaultsDateToToday() throws Exception {
        mvc.perform(get("/transactions/new").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"" + LocalDate.now() + "\"")));
    }

    @Test
    void editFormIsFilledFromTransaction() throws Exception {
        when(service.get(1L, 5L)).thenReturn(tx(5, 11, "EXPENSE", "2024-02-10", 1250, "bread"));

        mvc.perform(get("/transactions/5/edit").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(content().string(containsString("Edit transaction")))
                .andExpect(content().string(containsString("value=\"12.50\"")))
                .andExpect(content().string(containsString("value=\"2024-02-10\"")))
                .andExpect(content().string(containsString("value=\"bread\"")))
                .andExpect(content().string(containsString("value=\"5\"")));
    }

    @Test
    void editUnknownTransactionIsNotFound() throws Exception {
        when(service.get(1L, 99L)).thenReturn(null);

        mvc.perform(get("/transactions/99/edit").with(user(ALICE)))
                .andExpect(status().isNotFound());
    }

    // ---- save ----

    @Test
    void saveSuccessRedirectsToList() throws Exception {
        mvc.perform(post("/transactions/save").with(user(ALICE)).with(csrf())
                .param("categoryId", "11")
                .param("date", "2024-02-10")
                .param("amount", "12.34")
                .param("description", "bread"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/transactions"));

        verify(service).save(1L, null, 11L, "2024-02-10", "12.34", "bread");
    }

    @Test
    void saveExistingPassesId() throws Exception {
        mvc.perform(post("/transactions/save").with(user(ALICE)).with(csrf())
                .param("id", "5")
                .param("categoryId", "11")
                .param("date", "2024-02-10")
                .param("amount", "1")
                .param("description", ""))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/transactions"));

        verify(service).save(1L, 5L, 11L, "2024-02-10", "1", "");
    }

    @Test
    void saveValidationErrorRerendersFormWithMessageAndInput() throws Exception {
        doThrow(new IllegalArgumentException("Invalid amount"))
                .when(service).save(anyLong(), any(), any(), any(), any(), any());

        mvc.perform(post("/transactions/save").with(user(ALICE)).with(csrf())
                .param("categoryId", "11")
                .param("date", "2024-02-10")
                .param("amount", "abc")
                .param("description", "bread"))
                .andExpect(status().isOk())
                .andExpect(view().name("transaction-form"))
                .andExpect(model().attribute("error", "Invalid amount"))
                .andExpect(content().string(containsString("Invalid amount")))
                .andExpect(content().string(containsString("value=\"abc\"")))
                .andExpect(content().string(containsString("value=\"bread\"")))
                .andExpect(content().string(containsString("New transaction")));
    }

    // ---- delete ----

    @Test
    void deleteRedirectsToList() throws Exception {
        mvc.perform(post("/transactions/5/delete").with(user(ALICE)).with(csrf()))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/transactions"));

        verify(service).delete(1L, 5L);
    }
}
