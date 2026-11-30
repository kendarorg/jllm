package com.example.expenses.web;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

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
import com.example.expenses.service.CategoryService;

@WebMvcTest(CategoryController.class)
@Import({ SecurityConfig.class, Fmt.class })
class CategoryControllerTest {

    private static final AppUser ALICE = new AppUser(1L, "alice", "x");

    @Autowired
    MockMvc mvc;

    @MockBean
    CategoryService categories;

    private static Category category(long id, String name, String type, long total) {
        Category c = new Category();
        c.id = id;
        c.name = name;
        c.type = type;
        c.path = name;
        c.total = total;
        return c;
    }

    @BeforeEach
    void stubTree() {
        Category food = category(10, "Food", "EXPENSE", 2500);
        Category groceries = category(11, "Groceries", "EXPENSE", 2500);
        groceries.parentId = 10L;
        groceries.depth = 1;
        food.children.add(groceries);
        Category salary = category(12, "Salary", "INCOME", 100000);
        List<Category> roots = new ArrayList<>(Arrays.asList(salary, food));
        when(categories.tree(anyLong(), any(), any())).thenReturn(roots);
    }

    @Test
    void unauthenticatedRequestsRedirectToLogin() throws Exception {
        mvc.perform(get("/categories")).andExpect(status().isFound())
                .andExpect(redirectedUrlPattern("**/login"));
        verifyNoMoreInteractions(categories);
    }

    @Test
    void listSplitsRootsIntoExpenseAndIncomeTrees() throws Exception {
        mvc.perform(get("/categories").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(view().name("categories"))
                .andExpect(model().attribute("active", "categories"))
                .andExpect(model().attribute("expenseTree", hasSize(1)))
                .andExpect(model().attribute("incomeTree", hasSize(1)))
                .andExpect(content().string(containsString("Food")))
                .andExpect(content().string(containsString("Groceries")))
                .andExpect(content().string(containsString("Salary")))
                .andExpect(content().string(containsString("25.00")))
                .andExpect(content().string(containsString("1,000.00")))
                .andExpect(content().string(containsString("/categories/11/rename")))
                .andExpect(content().string(containsString("/categories/10/delete")));

        verify(categories).tree(1L, null, null);
    }

    @Test
    void listShowsPlaceholdersWhenEmpty() throws Exception {
        when(categories.tree(anyLong(), any(), any())).thenReturn(new ArrayList<>());

        mvc.perform(get("/categories").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("expenseTree", hasSize(0)))
                .andExpect(model().attribute("incomeTree", hasSize(0)))
                .andExpect(content().string(containsString("None yet.")));
    }

    @Test
    void listShowsFlashError() throws Exception {
        mvc.perform(get("/categories").with(user(ALICE)).flashAttr("error", "Category not found"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Category not found")));
    }

    // ---- add ----

    @Test
    void addTopLevelCategoryRedirects() throws Exception {
        mvc.perform(post("/categories").with(user(ALICE)).with(csrf())
                .param("name", "Pets").param("type", "EXPENSE"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attributeCount(0));

        verify(categories).add(1L, null, "Pets", "EXPENSE");
    }

    @Test
    void addChildCategoryPassesParentId() throws Exception {
        mvc.perform(post("/categories").with(user(ALICE)).with(csrf())
                .param("name", "Dog food").param("parentId", "10"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/categories"));

        verify(categories).add(1L, 10L, "Dog food", null);
    }

    @Test
    void addFailureSetsFlashErrorAndRedirects() throws Exception {
        when(categories.add(anyLong(), any(), any(), any()))
                .thenThrow(new IllegalArgumentException("Category name must be 1-60 characters"));

        mvc.perform(post("/categories").with(user(ALICE)).with(csrf())
                .param("name", " ").param("type", "EXPENSE"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category name must be 1-60 characters"));
    }

    @Test
    void addWithoutNameIsBadRequest() throws Exception {
        mvc.perform(post("/categories").with(user(ALICE)).with(csrf()).param("type", "EXPENSE"))
                .andExpect(status().isBadRequest());
    }

    // ---- rename ----

    @Test
    void renameRedirects() throws Exception {
        mvc.perform(post("/categories/10/rename").with(user(ALICE)).with(csrf()).param("name", "Meals"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attributeCount(0));

        verify(categories).rename(1L, 10L, "Meals");
    }

    @Test
    void renameFailureSetsFlashError() throws Exception {
        doThrow(new IllegalArgumentException("Category not found"))
                .when(categories).rename(anyLong(), anyLong(), any());

        mvc.perform(post("/categories/99/rename").with(user(ALICE)).with(csrf()).param("name", "X"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category not found"));
    }

    // ---- delete ----

    @Test
    void deleteRedirects() throws Exception {
        mvc.perform(post("/categories/10/delete").with(user(ALICE)).with(csrf()))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attributeCount(0));

        verify(categories).delete(1L, 10L);
    }

    @Test
    void deleteFailureSetsFlashError() throws Exception {
        doThrow(new IllegalArgumentException("Category has transactions"))
                .when(categories).delete(anyLong(), anyLong());

        mvc.perform(post("/categories/10/delete").with(user(ALICE)).with(csrf()))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category has transactions"));
    }

    // ---- CSRF ----

    @Test
    void postsWithoutCsrfAreForbidden() throws Exception {
        mvc.perform(post("/categories").with(user(ALICE)).param("name", "X"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/categories/10/rename").with(user(ALICE)).param("name", "X"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/categories/10/delete").with(user(ALICE)))
                .andExpect(status().isForbidden());
        verifyNoMoreInteractions(categories);
    }
}
