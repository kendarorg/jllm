package com.example.expenses.web;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import com.example.expenses.service.StatsService;

@WebMvcTest(DashboardController.class)
@Import({ SecurityConfig.class, Fmt.class })
class DashboardControllerTest {

    private static final AppUser ALICE = new AppUser(1L, "alice", "x");

    @Autowired
    MockMvc mvc;

    @MockBean
    StatsService stats;

    @MockBean
    CategoryService categories;

    @BeforeEach
    void stubServices() {
        Map<String, Long> summary = new LinkedHashMap<>();
        summary.put("income", 1234567L);
        summary.put("expense", 200000L);
        summary.put("balance", 1034567L);
        when(stats.summary(anyLong(), any(), any())).thenReturn(summary);

        Category food = category(10, "Food", "EXPENSE", 200000);
        Category salary = category(11, "Salary", "INCOME", 1234567);
        List<Category> tree = new ArrayList<>(Arrays.asList(salary, food));
        when(categories.tree(anyLong(), any(), any())).thenReturn(tree);
    }

    private static Category category(long id, String name, String type, long total) {
        Category c = new Category();
        c.id = id;
        c.name = name;
        c.type = type;
        c.path = name;
        c.total = total;
        c.own = total;
        return c;
    }

    @Test
    void unauthenticatedRequestRedirectsToLogin() throws Exception {
        mvc.perform(get("/"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/api/stats/monthly"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrlPattern("**/login"));
        verifyNoInteractions(stats);
    }

    @Test
    void dashboardUsesDefaultPeriodAndRendersTotals() throws Exception {
        LocalDate today = LocalDate.now();

        mvc.perform(get("/").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(view().name("dashboard"))
                .andExpect(model().attribute("active", "dashboard"))
                .andExpect(model().attributeExists("period", "presets", "summary", "tree"))
                .andExpect(content().string(containsString("12,345.67")))
                .andExpect(content().string(containsString("2,000.00")))
                .andExpect(content().string(containsString("10,345.67")))
                .andExpect(content().string(containsString("Food")))
                .andExpect(content().string(containsString("Salary")))
                .andExpect(content().string(containsString("This month")))
                .andExpect(content().string(containsString("alice")));

        verify(stats).summary(1L, today.withDayOfYear(1), today);
        verify(categories).tree(1L, today.withDayOfYear(1).toString(), today.toString());
    }

    @Test
    void dashboardUsesGivenFromAndTo() throws Exception {
        mvc.perform(get("/").param("from", "2024-02-01").param("to", "2024-02-29").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"2024-02-01\"")))
                .andExpect(content().string(containsString("value=\"2024-02-29\"")));

        ArgumentCaptor<LocalDate> from = ArgumentCaptor.forClass(LocalDate.class);
        ArgumentCaptor<LocalDate> to = ArgumentCaptor.forClass(LocalDate.class);
        verify(stats).summary(eq(1L), from.capture(), to.capture());
        org.junit.jupiter.api.Assertions.assertEquals(LocalDate.of(2024, 2, 1), from.getValue());
        org.junit.jupiter.api.Assertions.assertEquals(LocalDate.of(2024, 2, 29), to.getValue());
        verify(categories).tree(1L, "2024-02-01", "2024-02-29");
    }

    @Test
    void dashboardSwapsReversedBounds() throws Exception {
        mvc.perform(get("/").param("from", "2024-05-31").param("to", "2024-05-01").with(user(ALICE)))
                .andExpect(status().isOk());
        verify(stats).summary(1L, LocalDate.of(2024, 5, 1), LocalDate.of(2024, 5, 31));
    }

    @Test
    void dashboardWithInvalidDateIsBadRequest() throws Exception {
        mvc.perform(get("/").param("from", "not-a-date").with(user(ALICE)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void dashboardRendersEmptyTree() throws Exception {
        when(categories.tree(anyLong(), any(), any())).thenReturn(new ArrayList<>());
        mvc.perform(get("/").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("No categories yet.")));
    }

    @Test
    void byCategoryPassesParsedArgumentsAndReturnsJson() throws Exception {
        Map<String, Object> slice1 = new LinkedHashMap<>();
        slice1.put("id", 5L);
        slice1.put("label", "Groceries");
        slice1.put("value", 10.5);
        slice1.put("drill", true);
        Map<String, Object> slice2 = new LinkedHashMap<>();
        slice2.put("id", null);
        slice2.put("label", "Food (this category)");
        slice2.put("value", 3.0);
        slice2.put("drill", false);
        List<Map<String, Object>> slices = new ArrayList<>();
        slices.add(slice1);
        slices.add(slice2);
        when(stats.byCategory(anyLong(), anyString(), any(), any(), any())).thenReturn(slices);

        mvc.perform(get("/api/stats/by-category")
                .param("type", "EXPENSE")
                .param("parentId", "7")
                .param("from", "2024-01-01")
                .param("to", "2024-03-31")
                .with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].id").value(5))
                .andExpect(jsonPath("$[0].label").value("Groceries"))
                .andExpect(jsonPath("$[0].value").value(10.5))
                .andExpect(jsonPath("$[0].drill").value(true))
                .andExpect(jsonPath("$[1].id").doesNotExist())
                .andExpect(jsonPath("$[1].drill").value(false));

        verify(stats).byCategory(eq(1L), eq("EXPENSE"), eq(LocalDate.of(2024, 1, 1)),
                eq(LocalDate.of(2024, 3, 31)), eq(7L));
    }

    @Test
    void byCategoryWithoutParentAndDatesUsesDefaults() throws Exception {
        when(stats.byCategory(anyLong(), anyString(), any(), any(), any())).thenReturn(new ArrayList<>());
        LocalDate today = LocalDate.now();

        mvc.perform(get("/api/stats/by-category").param("type", "INCOME").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        verify(stats).byCategory(eq(1L), eq("INCOME"), eq(today.withDayOfYear(1)), eq(today), isNull());
    }

    @Test
    void byCategoryRequiresType() throws Exception {
        mvc.perform(get("/api/stats/by-category").with(user(ALICE)))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(stats);
    }

    @Test
    void monthlyPassesParsedArgumentsAndReturnsJson() throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("labels", Arrays.asList("2024-01", "2024-02"));
        result.put("income", Arrays.asList(100.0, 0.0));
        result.put("expense", Arrays.asList(25.5, 10.0));
        when(stats.monthly(anyLong(), any(), any())).thenReturn(result);

        mvc.perform(get("/api/stats/monthly")
                .param("from", "2024-01-01")
                .param("to", "2024-02-29")
                .with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.labels", hasSize(2)))
                .andExpect(jsonPath("$.labels[0]").value("2024-01"))
                .andExpect(jsonPath("$.income[0]").value(100.0))
                .andExpect(jsonPath("$.expense[0]").value(25.5))
                .andExpect(jsonPath("$.expense[1]").value(10.0));

        verify(stats).monthly(1L, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 2, 29));
    }

    @Test
    void monthlyDefaultsToCurrentYear() throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("labels", new ArrayList<String>());
        result.put("income", new ArrayList<Double>());
        result.put("expense", new ArrayList<Double>());
        when(stats.monthly(anyLong(), any(), any())).thenReturn(result);
        LocalDate today = LocalDate.now();

        mvc.perform(get("/api/stats/monthly").with(user(ALICE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.labels").isArray());

        verify(stats).monthly(1L, today.withDayOfYear(1), today);
    }
}
