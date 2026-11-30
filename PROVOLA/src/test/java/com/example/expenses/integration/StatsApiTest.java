package com.example.expenses.integration;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.example.expenses.model.AppUser;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.TransactionService;
import com.example.expenses.service.UserService;

@SpringBootTest(properties = "spring.datasource.url=jdbc:sqlite:target/it-stats.db?foreign_keys=on")
@AutoConfigureMockMvc
class StatsApiTest {

    @Autowired MockMvc mvc;
    @Autowired UserService users;
    @Autowired CategoryService categories;
    @Autowired TransactionService transactions;

    private AppUser newUser() {
        String name = "it" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        users.register(name, "secret1", "secret1");
        return (AppUser) users.loadUserByUsername(name);
    }

    private long catId(AppUser u, String name) {
        return categories.flat(u.getId()).stream().filter(c -> c.name.equals(name)).findFirst().get().id;
    }

    private void tx(AppUser u, String category, String date, String amount) {
        transactions.save(u.getId(), null, catId(u, category), date, amount, null);
    }

    @Test
    void byCategoryWithoutParentListsRootsOfRequestedType() throws Exception {
        AppUser u = newUser();
        tx(u, "Groceries", "2023-03-10", "10.50");
        tx(u, "Restaurants", "2023-03-11", "20.25");
        tx(u, "Rent", "2023-03-12", "100");
        tx(u, "Salary", "2023-03-13", "2000");

        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE")
                .param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[*].label", contains("Food", "Housing")))
                // currency units, not cents
                .andExpect(jsonPath("$[0].value").value(30.75))
                .andExpect(jsonPath("$[0].drill").value(true))
                .andExpect(jsonPath("$[0].id").value(catId(u, "Food")))
                .andExpect(jsonPath("$[1].value").value(100.0))
                .andExpect(jsonPath("$[1].drill").value(true));

        mvc.perform(get("/api/stats/by-category").param("type", "INCOME")
                .param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].label").value("Work"))
                .andExpect(jsonPath("$[0].value").value(2000.0));
    }

    @Test
    void byCategoryWithParentListsChildren() throws Exception {
        AppUser u = newUser();
        tx(u, "Groceries", "2023-03-10", "10.50");
        tx(u, "Restaurants", "2023-03-11", "20.25");
        tx(u, "Food", "2023-03-12", "5");
        tx(u, "Rent", "2023-03-12", "100");

        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE")
                .param("parentId", String.valueOf(catId(u, "Food")))
                .param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                // money booked directly on the parent comes first and cannot be drilled into
                .andExpect(jsonPath("$[0].label").value("Food (this category)"))
                .andExpect(jsonPath("$[0].id").value(nullValue()))
                .andExpect(jsonPath("$[0].value").value(5.0))
                .andExpect(jsonPath("$[0].drill").value(false))
                .andExpect(jsonPath("$[1].label").value("Groceries"))
                .andExpect(jsonPath("$[1].id").value(catId(u, "Groceries")))
                .andExpect(jsonPath("$[1].value").value(10.5))
                .andExpect(jsonPath("$[1].drill").value(false))
                .andExpect(jsonPath("$[2].label").value("Restaurants"))
                .andExpect(jsonPath("$[2].value").value(20.25));

        // a leaf has no children and nothing booked on it other than its own money
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE")
                .param("parentId", String.valueOf(catId(u, "Fuel")))
                .param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void byCategoryRespectsPeriodAndEmptyResultIsEmptyArray() throws Exception {
        AppUser u = newUser();
        tx(u, "Groceries", "2023-03-10", "10.50");

        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE")
                .param("from", "2023-04-01").param("to", "2023-04-30").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
        // bounds are inclusive
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE")
                .param("from", "2023-03-10").param("to", "2023-03-10").with(user(u)))
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].value").value(10.5));
    }

    @Test
    void byCategoryRequiresTypeAndLogin() throws Exception {
        AppUser u = newUser();
        mvc.perform(get("/api/stats/by-category").with(user(u))).andExpect(status().isBadRequest());
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE").param("from", "not-a-date").with(user(u)))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/stats/by-category").param("type", "EXPENSE"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(get("/api/stats/monthly"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    void monthlyLabelsCoverEveryMonthInRange() throws Exception {
        AppUser u = newUser();
        tx(u, "Groceries", "2023-01-05", "50");      // before 'from': excluded
        tx(u, "Groceries", "2023-01-15", "12.34");
        tx(u, "Salary", "2023-03-20", "1000.50");
        tx(u, "Restaurants", "2023-03-21", "0.99");
        tx(u, "Rent", "2023-04-05", "7");            // on 'to': included
        tx(u, "Rent", "2023-04-06", "999");          // after 'to': excluded

        mvc.perform(get("/api/stats/monthly").param("from", "2023-01-10").param("to", "2023-04-05").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.labels", contains("2023-01", "2023-02", "2023-03", "2023-04")))
                .andExpect(jsonPath("$.income", hasSize(4)))
                .andExpect(jsonPath("$.expense", hasSize(4)))
                .andExpect(jsonPath("$.income[0]").value(0.0))
                .andExpect(jsonPath("$.income[1]").value(0.0))
                .andExpect(jsonPath("$.income[2]").value(1000.5))
                .andExpect(jsonPath("$.income[3]").value(0.0))
                .andExpect(jsonPath("$.expense[0]").value(12.34))
                .andExpect(jsonPath("$.expense[1]").value(0.0))
                .andExpect(jsonPath("$.expense[2]").value(0.99))
                .andExpect(jsonPath("$.expense[3]").value(7.0));
    }

    @Test
    void monthlyCrossesYearBoundaryAndSwapsReversedBounds() throws Exception {
        AppUser u = newUser();
        tx(u, "Salary", "2022-12-31", "100");

        String[] expected = {"2022-11", "2022-12", "2023-01", "2023-02"};
        mvc.perform(get("/api/stats/monthly").param("from", "2022-11-20").param("to", "2023-02-10").with(user(u)))
                .andExpect(jsonPath("$.labels", contains(expected)))
                .andExpect(jsonPath("$.income[1]").value(100.0))
                .andExpect(jsonPath("$.income[0]").value(0.0));
        // from after to: the range is swapped
        mvc.perform(get("/api/stats/monthly").param("from", "2023-02-10").param("to", "2022-11-20").with(user(u)))
                .andExpect(jsonPath("$.labels", contains(expected)))
                .andExpect(jsonPath("$.income[1]").value(100.0));
    }

    @Test
    void monthlySingleDayRangeHasOneLabel() throws Exception {
        AppUser u = newUser();
        tx(u, "Groceries", "2023-06-15", "3.20");
        mvc.perform(get("/api/stats/monthly").param("from", "2023-06-15").param("to", "2023-06-15").with(user(u)))
                .andExpect(jsonPath("$.labels", contains("2023-06")))
                .andExpect(jsonPath("$.expense[0]").value(3.2))
                .andExpect(jsonPath("$.income[0]").value(0.0));
    }

    @Test
    void monthlyDefaultsToCurrentYearUntilToday() throws Exception {
        AppUser u = newUser();
        LocalDate today = LocalDate.now();
        mvc.perform(get("/api/stats/monthly").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.labels", hasSize(today.getMonthValue())))
                .andExpect(jsonPath("$.labels[0]").value(today.getYear() + "-01"))
                .andExpect(jsonPath("$.labels[" + (today.getMonthValue() - 1) + "]")
                        .value(YearMonth.from(today).toString()))
                .andExpect(jsonPath("$.income", hasSize(today.getMonthValue())))
                .andExpect(jsonPath("$.expense", hasSize(today.getMonthValue())));
    }

    @Test
    void dashboardRendersTotalsForPeriod() throws Exception {
        AppUser u = newUser();
        tx(u, "Groceries", "2023-01-15", "12.34");
        tx(u, "Salary", "2023-03-20", "1000.50");
        tx(u, "Salary", "2022-03-20", "777.77"); // outside the period

        mvc.perform(get("/").param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(view().name("dashboard"))
                .andExpect(content().string(containsString("1,000.50")))   // income
                .andExpect(content().string(containsString("12.34")))      // expenses
                .andExpect(content().string(containsString("988.16")))     // balance
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("777.77"))))
                .andExpect(content().string(containsString("2023-01-01")))
                .andExpect(content().string(containsString("2023-12-31")))
                .andExpect(model().attribute("summary",
                        org.hamcrest.Matchers.hasEntry("income", 100050L)))
                .andExpect(model().attribute("summary",
                        org.hamcrest.Matchers.hasEntry("expense", 1234L)))
                .andExpect(model().attribute("summary",
                        org.hamcrest.Matchers.hasEntry("balance", 98816L)));

        // widening the period includes the older income
        mvc.perform(get("/").param("from", "2022-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(content().string(containsString("1,778.27")));
    }

    @Test
    void dashboardShowsNegativeBalanceAndEmptyState() throws Exception {
        AppUser u = newUser();
        tx(u, "Groceries", "2023-01-15", "50");
        mvc.perform(get("/").param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("-50.00")));

        AppUser empty = newUser();
        mvc.perform(get("/").param("from", "2023-01-01").param("to", "2023-12-31").with(user(empty)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("0.00")))
                .andExpect(model().attribute("summary", org.hamcrest.Matchers.hasEntry("balance", 0L)));
    }

    @Test
    void dashboardCategoryTreeShowsRolledUpPeriodTotals() throws Exception {
        AppUser u = newUser();
        tx(u, "Groceries", "2023-03-10", "10.50");
        tx(u, "Restaurants", "2023-03-11", "20.25");
        tx(u, "Groceries", "2022-03-11", "999.99"); // outside

        mvc.perform(get("/").param("from", "2023-01-01").param("to", "2023-12-31").with(user(u)))
                .andExpect(content().string(containsString("30.75")))   // Food
                .andExpect(content().string(containsString("10.50")))
                .andExpect(content().string(containsString("20.25")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("999.99"))));

        assertEquals(3075, categories.tree(u.getId(), "2023-01-01", "2023-12-31").stream()
                .filter(c -> c.name.equals("Food")).findFirst().get().total);
    }

    @Test
    void dashboardRequiresLogin() throws Exception {
        mvc.perform(get("/")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrlPattern("**/login"));
    }
}
