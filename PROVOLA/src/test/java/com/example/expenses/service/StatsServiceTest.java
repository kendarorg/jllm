package com.example.expenses.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.example.expenses.model.Category;
import com.example.expenses.repo.CategoryRepository;
import com.example.expenses.repo.TransactionRepository;

/** Uses a real CategoryService on top of mocked repositories so that tree building is exercised too. */
@ExtendWith(MockitoExtension.class)
class StatsServiceTest {

    private static final long USER = 1L;
    private static final LocalDate FROM = LocalDate.of(2024, 1, 1);
    private static final LocalDate TO = LocalDate.of(2024, 12, 31);

    @Mock
    CategoryRepository categories;
    @Mock
    TransactionRepository transactions;

    StatsService service;

    @BeforeEach
    void setUp() {
        service = new StatsService(new CategoryService(categories, transactions), transactions);
    }

    private static Category cat(long id, Long parentId, String name, String type) {
        Category c = new Category();
        c.id = id;
        c.parentId = parentId;
        c.name = name;
        c.type = type;
        return c;
    }

    /**
     * Food(1, EXPENSE) own 300 > Groceries(2) own 1000, Restaurants(3) own 0; Rent(4, EXPENSE) own 50000;
     * Salary(5, INCOME) own 0 > Bonus(6) own 7000; Unused(7, EXPENSE) own 0.
     */
    private void givenSampleData() {
        when(categories.findAll(USER)).thenReturn(new ArrayList<>(Arrays.asList(
                cat(1, null, "Food", "EXPENSE"),
                cat(2, 1L, "Groceries", "EXPENSE"),
                cat(3, 1L, "Restaurants", "EXPENSE"),
                cat(4, null, "Rent", "EXPENSE"),
                cat(5, null, "Salary", "INCOME"),
                cat(6, 5L, "Bonus", "INCOME"),
                cat(7, null, "Unused", "EXPENSE"))));
        Map<Long, Long> sums = new HashMap<>();
        sums.put(1L, 300L);
        sums.put(2L, 1000L);
        sums.put(4L, 50000L);
        sums.put(6L, 7000L);
        when(categories.sumsByCategory(USER, "2024-01-01", "2024-12-31")).thenReturn(sums);
    }

    // ---------- summary ----------

    @Test
    void summary_totalsIncomeExpenseAndBalance() {
        givenSampleData();

        Map<String, Long> s = service.summary(USER, FROM, TO);

        assertThat(s).containsEntry("income", 7000L)
                .containsEntry("expense", 51300L)
                .containsEntry("balance", 7000L - 51300L);
    }

    @Test
    void summary_keepsKeyOrderIncomeExpenseBalance() {
        givenSampleData();

        assertThat(service.summary(USER, FROM, TO).keySet()).containsExactly("income", "expense", "balance");
    }

    @Test
    void summary_withoutDataIsAllZero() {
        when(categories.findAll(USER)).thenReturn(new ArrayList<>());
        when(categories.sumsByCategory(USER, "2024-01-01", "2024-12-31")).thenReturn(new HashMap<>());

        Map<String, Long> s = service.summary(USER, FROM, TO);

        assertThat(s).containsEntry("income", 0L).containsEntry("expense", 0L).containsEntry("balance", 0L);
    }

    @Test
    void summary_passesIsoDatesOfThePeriodToTheRepository() {
        givenSampleData();

        service.summary(USER, FROM, TO);

        verify(categories).sumsByCategory(USER, "2024-01-01", "2024-12-31");
    }

    // ---------- byCategory ----------

    @Test
    void byCategory_rootsOfExpenseTypeUseRollUpTotals() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "EXPENSE", FROM, TO, null);

        assertThat(slices).hasSize(2);
        assertThat(slices.get(0)).containsEntry("id", 1L)
                .containsEntry("label", "Food")
                .containsEntry("value", 13.0)
                .containsEntry("drill", true);
        assertThat(slices.get(1)).containsEntry("id", 4L)
                .containsEntry("label", "Rent")
                .containsEntry("value", 500.0)
                .containsEntry("drill", false);
    }

    @Test
    void byCategory_rootsOfIncomeTypeOnlyContainIncome() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "INCOME", FROM, TO, null);

        assertThat(slices).hasSize(1);
        assertThat(slices.get(0)).containsEntry("id", 5L)
                .containsEntry("label", "Salary")
                .containsEntry("value", 70.0)
                .containsEntry("drill", true);
    }

    @Test
    void byCategory_skipsCategoriesWithZeroTotal() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "EXPENSE", FROM, TO, null);

        assertThat(slices).extracting(m -> m.get("label")).doesNotContain("Unused");
    }

    @Test
    void byCategory_unknownTypeGivesNoSlices() {
        givenSampleData();

        assertThat(service.byCategory(USER, "OTHER", FROM, TO, null)).isEmpty();
    }

    @Test
    void byCategory_drillIntoParentAddsThisCategorySliceFirst() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "EXPENSE", FROM, TO, 1L);

        assertThat(slices).hasSize(2);
        assertThat(slices.get(0)).containsEntry("id", null)
                .containsEntry("label", "Food (this category)")
                .containsEntry("value", 3.0)
                .containsEntry("drill", false);
        assertThat(slices.get(1)).containsEntry("id", 2L)
                .containsEntry("label", "Groceries")
                .containsEntry("value", 10.0)
                .containsEntry("drill", false);
    }

    @Test
    void byCategory_drillSkipsZeroTotalChildren() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "EXPENSE", FROM, TO, 1L);

        assertThat(slices).extracting(m -> m.get("label")).doesNotContain("Restaurants");
    }

    @Test
    void byCategory_noThisCategorySliceWhenParentOwnIsZero() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "INCOME", FROM, TO, 5L);

        assertThat(slices).hasSize(1);
        assertThat(slices.get(0)).containsEntry("id", 6L)
                .containsEntry("label", "Bonus")
                .containsEntry("value", 70.0)
                .containsEntry("drill", false);
    }

    @Test
    void byCategory_drillIntoLeafWithOwnAmountOnlyShowsThisCategorySlice() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "EXPENSE", FROM, TO, 2L);

        assertThat(slices).hasSize(1);
        assertThat(slices.get(0)).containsEntry("id", null)
                .containsEntry("label", "Groceries (this category)")
                .containsEntry("value", 10.0)
                .containsEntry("drill", false);
    }

    @Test
    void byCategory_drillIntoUnknownParentGivesNoSlices() {
        givenSampleData();

        assertThat(service.byCategory(USER, "EXPENSE", FROM, TO, 999L)).isEmpty();
    }

    @Test
    void byCategory_typeIsIgnoredWhenDrillingIntoAParent() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "INCOME", FROM, TO, 1L);

        assertThat(slices).extracting(m -> m.get("label")).containsExactly("Food (this category)", "Groceries");
    }

    @Test
    void byCategory_drillFlagIsTrueOnlyForCategoriesWithChildren() {
        givenSampleData();

        List<Map<String, Object>> slices = service.byCategory(USER, "EXPENSE", FROM, TO, null);

        assertThat(slices).extracting(m -> m.get("drill")).containsExactly(true, false);
    }

    // ---------- monthly ----------

    @Test
    void monthly_fillsMonthsWithoutDataWithZero() {
        Map<String, Map<String, Long>> data = new LinkedHashMap<>();
        Map<String, Long> feb = new HashMap<>();
        feb.put("INCOME", 100000L);
        feb.put("EXPENSE", 2550L);
        data.put("2024-02", feb);
        when(transactions.monthlyTotals(USER, "2024-01-01", "2024-04-30")).thenReturn(data);

        Map<String, Object> m = service.monthly(USER, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 4, 30));

        assertThat(m.get("labels")).isEqualTo(Arrays.asList("2024-01", "2024-02", "2024-03", "2024-04"));
        assertThat(m.get("income")).isEqualTo(Arrays.asList(0.0, 1000.0, 0.0, 0.0));
        assertThat(m.get("expense")).isEqualTo(Arrays.asList(0.0, 25.5, 0.0, 0.0));
    }

    @Test
    void monthly_rangeSpanningYearsIsOrderedChronologically() {
        Map<String, Map<String, Long>> data = new LinkedHashMap<>();
        data.put("2023-12", Map.of("EXPENSE", 1000L));
        data.put("2024-02", Map.of("EXPENSE", 100L, "INCOME", 5L));
        when(transactions.monthlyTotals(USER, "2023-11-15", "2024-02-10")).thenReturn(data);

        Map<String, Object> m = service.monthly(USER, LocalDate.of(2023, 11, 15), LocalDate.of(2024, 2, 10));

        assertThat(m.get("labels")).isEqualTo(Arrays.asList("2023-11", "2023-12", "2024-01", "2024-02"));
        assertThat(m.get("income")).isEqualTo(Arrays.asList(0.0, 0.0, 0.0, 0.05));
        assertThat(m.get("expense")).isEqualTo(Arrays.asList(0.0, 10.0, 0.0, 1.0));
    }

    @Test
    void monthly_monthWithOnlyIncomeHasZeroExpense() {
        Map<String, Map<String, Long>> data = new LinkedHashMap<>();
        data.put("2024-05", Map.of("INCOME", 20000L));
        when(transactions.monthlyTotals(USER, "2024-05-01", "2024-05-31")).thenReturn(data);

        Map<String, Object> m = service.monthly(USER, LocalDate.of(2024, 5, 1), LocalDate.of(2024, 5, 31));

        assertThat(m.get("labels")).isEqualTo(Arrays.asList("2024-05"));
        assertThat(m.get("income")).isEqualTo(Arrays.asList(200.0));
        assertThat(m.get("expense")).isEqualTo(Arrays.asList(0.0));
    }

    @Test
    void monthly_withoutAnyDataStillListsEveryMonthOfTheRange() {
        when(transactions.monthlyTotals(USER, "2024-01-10", "2024-03-05")).thenReturn(new LinkedHashMap<>());

        Map<String, Object> m = service.monthly(USER, LocalDate.of(2024, 1, 10), LocalDate.of(2024, 3, 5));

        assertThat(m.get("labels")).isEqualTo(Arrays.asList("2024-01", "2024-02", "2024-03"));
        assertThat(m.get("income")).isEqualTo(Arrays.asList(0.0, 0.0, 0.0));
        assertThat(m.get("expense")).isEqualTo(Arrays.asList(0.0, 0.0, 0.0));
    }

    @Test
    void monthly_hasLabelsIncomeAndExpenseKeysInOrder() {
        when(transactions.monthlyTotals(USER, "2024-01-01", "2024-01-31")).thenReturn(new LinkedHashMap<>());

        Map<String, Object> m = service.monthly(USER, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31));

        assertThat(m.keySet()).containsExactly("labels", "income", "expense");
    }

    @Test
    void monthly_fromAfterToProducesEmptySeries() {
        when(transactions.monthlyTotals(USER, "2024-05-01", "2024-03-01")).thenReturn(new LinkedHashMap<>());

        Map<String, Object> m = service.monthly(USER, LocalDate.of(2024, 5, 1), LocalDate.of(2024, 3, 1));

        assertThat(m.get("labels")).isEqualTo(new ArrayList<String>());
        assertThat(m.get("income")).isEqualTo(new ArrayList<Double>());
        assertThat(m.get("expense")).isEqualTo(new ArrayList<Double>());
    }
}
