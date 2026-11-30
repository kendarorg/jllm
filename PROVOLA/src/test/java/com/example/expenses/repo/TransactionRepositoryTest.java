package com.example.expenses.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import com.example.expenses.model.Tx;

class TransactionRepositoryTest extends RepositoryTestSupport {

    private static final String FROM = "2024-01-01";
    private static final String TO = "2024-12-31";

    private CategoryRepository cats;
    private TransactionRepository repo;
    private long user1;
    private long user2;
    private long food;      // EXPENSE, user1
    private long salary;    // INCOME, user1
    private long otherCat;  // EXPENSE, user2

    @BeforeEach
    void setUp() {
        cats = new CategoryRepository(jdbc);
        repo = new TransactionRepository(jdbc);
        user1 = newUser("alice");
        user2 = newUser("bob");
        food = cats.insert(user1, null, "Food", "EXPENSE");
        salary = cats.insert(user1, null, "Salary", "INCOME");
        otherCat = cats.insert(user2, null, "Misc", "EXPENSE");
    }

    private static List<Long> ids(List<Tx> list) {
        return list.stream().map(t -> t.id).collect(Collectors.toList());
    }

    private static List<String> dates(List<Tx> list) {
        return list.stream().map(t -> t.date).collect(Collectors.toList());
    }

    // ---- insert / find ----

    @Test
    void insertAndFindPopulatesAllFieldsIncludingJoinedCategory() {
        long id = repo.insert(user1, food, "2024-03-10", 1250, "Lunch");
        assertTrue(id > 0);

        Tx t = repo.find(user1, id).orElseThrow(AssertionError::new);
        assertEquals(id, t.id);
        assertEquals(food, t.categoryId);
        assertEquals("Food", t.categoryName);
        assertEquals("EXPENSE", t.type);
        assertEquals("2024-03-10", t.date);
        assertEquals(1250L, t.amountCents);
        assertEquals("Lunch", t.description);
    }

    @Test
    void insertWithNullDescriptionIsAllowed() {
        long id = repo.insert(user1, food, "2024-03-10", 100, null);
        assertNull(repo.find(user1, id).get().description);
    }

    @Test
    void joinedTypeComesFromCategory() {
        long id = repo.insert(user1, salary, "2024-03-10", 500000, "March");
        Tx t = repo.find(user1, id).get();
        assertEquals("Salary", t.categoryName);
        assertEquals("INCOME", t.type);
    }

    @Test
    void findIsScopedToUser() {
        long id = repo.insert(user1, food, "2024-03-10", 100, null);
        assertTrue(repo.find(user1, id).isPresent());
        assertTrue(repo.find(user2, id).isEmpty());
    }

    @Test
    void findUnknownIdIsEmpty() {
        assertTrue(repo.find(user1, 777L).isEmpty());
    }

    // ---- update ----

    @Test
    void updateChangesAllFields() {
        long id = repo.insert(user1, food, "2024-03-10", 100, "old");

        int n = repo.update(user1, id, salary, "2024-04-01", 999, "new");

        assertEquals(1, n);
        Tx t = repo.find(user1, id).get();
        assertEquals(salary, t.categoryId);
        assertEquals("Salary", t.categoryName);
        assertEquals("INCOME", t.type);
        assertEquals("2024-04-01", t.date);
        assertEquals(999L, t.amountCents);
        assertEquals("new", t.description);
    }

    @Test
    void updateOtherUsersTransactionAffectsNothing() {
        long id = repo.insert(user1, food, "2024-03-10", 100, "old");

        int n = repo.update(user2, id, otherCat, "2025-01-01", 5, "hacked");

        assertEquals(0, n);
        Tx t = repo.find(user1, id).get();
        assertEquals(food, t.categoryId);
        assertEquals("2024-03-10", t.date);
        assertEquals(100L, t.amountCents);
        assertEquals("old", t.description);
    }

    @Test
    void updateWithZeroAmountViolatesCheck() {
        long id = repo.insert(user1, food, "2024-03-10", 100, "x");
        assertThrows(DataAccessException.class, () -> repo.update(user1, id, food, "2024-03-10", 0, "x"));
        assertEquals(100L, repo.find(user1, id).get().amountCents);
    }

    @Test
    void updateWithUnknownCategoryViolatesForeignKey() {
        long id = repo.insert(user1, food, "2024-03-10", 100, "x");
        assertThrows(DataAccessException.class, () -> repo.update(user1, id, 9999L, "2024-03-10", 100, "x"));
    }

    // ---- delete ----

    @Test
    void deleteRemovesTransaction() {
        long id = repo.insert(user1, food, "2024-03-10", 100, null);

        assertEquals(1, repo.delete(user1, id));

        assertTrue(repo.find(user1, id).isEmpty());
    }

    @Test
    void deleteOtherUsersTransactionAffectsZeroRows() {
        long id = repo.insert(user1, food, "2024-03-10", 100, null);

        assertEquals(0, repo.delete(user2, id));

        assertTrue(repo.find(user1, id).isPresent());
    }

    // ---- search ----

    @Test
    void searchDateRangeIsInclusive() {
        repo.insert(user1, food, "2024-01-31", 1, null);
        long a = repo.insert(user1, food, "2024-02-01", 2, null);
        long b = repo.insert(user1, food, "2024-02-15", 3, null);
        long c = repo.insert(user1, food, "2024-02-29", 4, null);
        repo.insert(user1, food, "2024-03-01", 5, null);

        List<Tx> result = repo.search(user1, "2024-02-01", "2024-02-29", null, null);

        assertEquals(List.of(c, b, a), ids(result));
    }

    @Test
    void searchIsScopedToUser() {
        long mine = repo.insert(user1, food, "2024-02-01", 1, null);
        repo.insert(user2, otherCat, "2024-02-01", 2, null);

        assertEquals(List.of(mine), ids(repo.search(user1, FROM, TO, null, null)));
    }

    @Test
    void searchWithNoMatchesIsEmpty() {
        repo.insert(user1, food, "2024-02-01", 1, null);
        assertTrue(repo.search(user1, "2030-01-01", "2030-12-31", null, null).isEmpty());
    }

    @Test
    void searchByTypeFiltersOnCategoryType() {
        long exp = repo.insert(user1, food, "2024-02-01", 10, null);
        long inc = repo.insert(user1, salary, "2024-02-02", 20, null);

        assertEquals(List.of(exp), ids(repo.search(user1, FROM, TO, "EXPENSE", null)));
        assertEquals(List.of(inc), ids(repo.search(user1, FROM, TO, "INCOME", null)));
        assertEquals(List.of(inc, exp), ids(repo.search(user1, FROM, TO, null, null)));
    }

    @Test
    void searchByCategoryIds() {
        long drinks = cats.insert(user1, food, "Drinks", "EXPENSE");
        long t1 = repo.insert(user1, food, "2024-02-01", 10, null);
        long t2 = repo.insert(user1, drinks, "2024-02-02", 20, null);
        long t3 = repo.insert(user1, salary, "2024-02-03", 30, null);

        assertEquals(List.of(t1), ids(repo.search(user1, FROM, TO, null, List.of(food))));
        assertEquals(List.of(t2, t1), ids(repo.search(user1, FROM, TO, null, List.of(food, drinks))));
        assertEquals(List.of(t3, t2), ids(repo.search(user1, FROM, TO, null, List.of(salary, drinks))));
    }

    @Test
    void searchWithEmptyCategoryCollectionReturnsEmptyList() {
        repo.insert(user1, food, "2024-02-01", 10, null);

        List<Tx> result = repo.search(user1, FROM, TO, null, Collections.<Long>emptyList());

        assertTrue(result.isEmpty());
    }

    @Test
    void searchWithNullCategoryCollectionHasNoCategoryRestriction() {
        long t1 = repo.insert(user1, food, "2024-02-01", 10, null);
        long t2 = repo.insert(user1, salary, "2024-02-02", 20, null);

        assertEquals(List.of(t2, t1), ids(repo.search(user1, FROM, TO, null, null)));
    }

    @Test
    void searchCategoryIdsOfOtherUserYieldNothing() {
        repo.insert(user2, otherCat, "2024-02-01", 10, null);
        assertTrue(repo.search(user1, FROM, TO, null, List.of(otherCat)).isEmpty());
    }

    @Test
    void searchCombinesTypeAndCategoryFilters() {
        repo.insert(user1, food, "2024-02-01", 10, null);
        long inc = repo.insert(user1, salary, "2024-02-02", 20, null);

        assertTrue(repo.search(user1, FROM, TO, "INCOME", List.of(food)).isEmpty());
        assertEquals(List.of(inc), ids(repo.search(user1, FROM, TO, "INCOME", List.of(food, salary))));
    }

    @Test
    void searchOrdersByDateDescThenIdDesc() {
        long a = repo.insert(user1, food, "2024-02-10", 1, null);
        long b = repo.insert(user1, food, "2024-02-20", 2, null);
        long c = repo.insert(user1, food, "2024-02-10", 3, null);
        long d = repo.insert(user1, food, "2024-02-20", 4, null);
        long e = repo.insert(user1, food, "2024-02-15", 5, null);

        List<Tx> result = repo.search(user1, FROM, TO, null, null);

        assertEquals(List.of(d, b, e, c, a), ids(result));
        assertEquals(List.of("2024-02-20", "2024-02-20", "2024-02-15", "2024-02-10", "2024-02-10"), dates(result));
    }

    @Test
    void searchPopulatesJoinedCategoryNameAndType() {
        repo.insert(user1, food, "2024-02-01", 10, "a");
        repo.insert(user1, salary, "2024-02-02", 20, "b");

        List<Tx> result = repo.search(user1, FROM, TO, null, null);

        assertEquals(2, result.size());
        assertEquals("Salary", result.get(0).categoryName);
        assertEquals("INCOME", result.get(0).type);
        assertEquals("Food", result.get(1).categoryName);
        assertEquals("EXPENSE", result.get(1).type);
    }

    @Test
    void searchWithManyCategoryIdsWorks() {
        long t = repo.insert(user1, food, "2024-02-01", 10, null);
        List<Long> many = new ArrayList<>();
        for (long i = 1000; i < 1200; i++) {
            many.add(i);
        }
        many.add(food);

        assertEquals(List.of(t), ids(repo.search(user1, FROM, TO, null, many)));
    }

    // ---- countInCategories ----

    @Test
    void countInCategoriesCountsMatchingTransactions() {
        repo.insert(user1, food, "2024-02-01", 10, null);
        repo.insert(user1, food, "2024-02-02", 10, null);
        repo.insert(user1, salary, "2024-02-03", 10, null);

        assertEquals(2L, repo.countInCategories(user1, List.of(food)));
        assertEquals(3L, repo.countInCategories(user1, List.of(food, salary)));
    }

    @Test
    void countInCategoriesWithEmptyCollectionIsZero() {
        repo.insert(user1, food, "2024-02-01", 10, null);
        assertEquals(0L, repo.countInCategories(user1, Collections.<Long>emptyList()));
    }

    @Test
    void countInCategoriesIsScopedToUser() {
        repo.insert(user2, otherCat, "2024-02-01", 10, null);
        assertEquals(0L, repo.countInCategories(user1, List.of(otherCat)));
        assertEquals(1L, repo.countInCategories(user2, List.of(otherCat)));
    }

    @Test
    void countInCategoriesWithNoTransactionsIsZero() {
        assertEquals(0L, repo.countInCategories(user1, List.of(food, salary)));
    }

    // ---- monthlyTotals ----

    @Test
    void monthlyTotalsGroupsPerMonthAndTypeInMonthOrder() {
        // inserted out of order on purpose
        repo.insert(user1, food, "2024-03-05", 300, null);
        repo.insert(user1, food, "2024-01-10", 100, null);
        repo.insert(user1, food, "2024-01-20", 50, null);
        repo.insert(user1, salary, "2024-01-25", 1000, null);
        repo.insert(user1, salary, "2024-03-25", 2000, null);
        repo.insert(user1, food, "2024-02-01", 70, null);

        Map<String, Map<String, Long>> totals = repo.monthlyTotals(user1, FROM, TO);

        assertEquals(List.of("2024-01", "2024-02", "2024-03"), new ArrayList<>(totals.keySet()));
        assertEquals(Long.valueOf(150), totals.get("2024-01").get("EXPENSE"));
        assertEquals(Long.valueOf(1000), totals.get("2024-01").get("INCOME"));
        assertEquals(Long.valueOf(70), totals.get("2024-02").get("EXPENSE"));
        assertNull(totals.get("2024-02").get("INCOME"));
        assertEquals(Long.valueOf(300), totals.get("2024-03").get("EXPENSE"));
        assertEquals(Long.valueOf(2000), totals.get("2024-03").get("INCOME"));
    }

    @Test
    void monthlyTotalsRespectsInclusiveRangeAndUser() {
        repo.insert(user1, food, "2024-01-31", 1, null);
        repo.insert(user1, food, "2024-02-01", 10, null);
        repo.insert(user1, food, "2024-02-29", 20, null);
        repo.insert(user1, food, "2024-03-01", 4, null);
        repo.insert(user2, otherCat, "2024-02-10", 999, null);

        Map<String, Map<String, Long>> totals = repo.monthlyTotals(user1, "2024-02-01", "2024-02-29");

        assertEquals(1, totals.size());
        assertEquals(Long.valueOf(30), totals.get("2024-02").get("EXPENSE"));
    }

    @Test
    void monthlyTotalsSeparatesSameMonthOfDifferentYears() {
        repo.insert(user1, food, "2023-05-01", 5, null);
        repo.insert(user1, food, "2024-05-01", 7, null);

        Map<String, Map<String, Long>> totals = repo.monthlyTotals(user1, "2023-01-01", "2024-12-31");

        assertEquals(List.of("2023-05", "2024-05"), new ArrayList<>(totals.keySet()));
        assertEquals(Long.valueOf(5), totals.get("2023-05").get("EXPENSE"));
        assertEquals(Long.valueOf(7), totals.get("2024-05").get("EXPENSE"));
    }

    @Test
    void monthlyTotalsEmptyWhenNoData() {
        assertTrue(repo.monthlyTotals(user1, FROM, TO).isEmpty());
    }

    // ---- constraints ----

    @Test
    void zeroAmountViolatesCheckConstraint() {
        assertThrows(DataAccessException.class, () -> repo.insert(user1, food, "2024-02-01", 0, null));
    }

    @Test
    void negativeAmountViolatesCheckConstraint() {
        assertThrows(DataAccessException.class, () -> repo.insert(user1, food, "2024-02-01", -5, null));
        assertTrue(repo.search(user1, FROM, TO, null, null).isEmpty());
    }

    @Test
    void unknownCategoryViolatesForeignKey() {
        assertThrows(DataAccessException.class, () -> repo.insert(user1, 9999L, "2024-02-01", 10, null));
    }

    @Test
    void unknownUserViolatesForeignKey() {
        assertThrows(DataAccessException.class, () -> repo.insert(9999L, food, "2024-02-01", 10, null));
    }

    @Test
    void deletingCategoryCascadesToItsTransactions() {
        long t1 = repo.insert(user1, food, "2024-02-01", 10, null);
        long t2 = repo.insert(user1, salary, "2024-02-02", 20, null);

        assertEquals(1, cats.delete(user1, food));

        assertTrue(repo.find(user1, t1).isEmpty());
        assertTrue(repo.find(user1, t2).isPresent());
        assertEquals(List.of(t2), ids(repo.search(user1, FROM, TO, null, null)));
    }

    @Test
    void deletingParentCategoryCascadesToChildTransactions() {
        long child = cats.insert(user1, food, "Drinks", "EXPENSE");
        long t1 = repo.insert(user1, child, "2024-02-01", 10, null);
        long t2 = repo.insert(user1, food, "2024-02-02", 20, null);
        long t3 = repo.insert(user1, salary, "2024-02-03", 30, null);

        assertEquals(1, cats.delete(user1, food));

        assertTrue(repo.find(user1, t1).isEmpty());
        assertTrue(repo.find(user1, t2).isEmpty());
        assertTrue(repo.find(user1, t3).isPresent());
        assertEquals(0L, repo.countInCategories(user1, List.of(food, child)));
    }
}
