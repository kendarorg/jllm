package com.example.expenses.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import com.example.expenses.model.Category;

class CategoryRepositoryTest extends RepositoryTestSupport {

    private CategoryRepository repo;
    private TransactionRepository txRepo;
    private long user1;
    private long user2;

    @BeforeEach
    void setUp() {
        repo = new CategoryRepository(jdbc);
        txRepo = new TransactionRepository(jdbc);
        user1 = newUser("alice");
        user2 = newUser("bob");
    }

    private static List<String> names(List<Category> list) {
        return list.stream().map(c -> c.name).collect(Collectors.toList());
    }

    @Test
    void insertRootCategoryHasNullParent() {
        long id = repo.insert(user1, null, "Food", "EXPENSE");
        assertTrue(id > 0);

        Category c = repo.find(user1, id).orElseThrow(AssertionError::new);
        assertEquals(id, c.id);
        assertNull(c.parentId);
        assertEquals("Food", c.name);
        assertEquals("EXPENSE", c.type);
    }

    @Test
    void insertChildCategoryKeepsParent() {
        long root = repo.insert(user1, null, "Food", "EXPENSE");
        long child = repo.insert(user1, root, "Restaurants", "EXPENSE");

        Category c = repo.find(user1, child).orElseThrow(AssertionError::new);
        assertEquals(Long.valueOf(root), c.parentId);
        assertEquals("Restaurants", c.name);
    }

    @Test
    void insertWithUnknownParentViolatesForeignKey() {
        assertThrows(DataAccessException.class, () -> repo.insert(user1, 9999L, "Orphan", "EXPENSE"));
    }

    @Test
    void insertWithUnknownUserViolatesForeignKey() {
        assertThrows(DataAccessException.class, () -> repo.insert(9999L, null, "Orphan", "EXPENSE"));
    }

    @Test
    void insertWithInvalidTypeViolatesCheckConstraint() {
        assertThrows(DataAccessException.class, () -> repo.insert(user1, null, "Bad", "OTHER"));
        assertTrue(repo.findAll(user1).isEmpty());
    }

    @Test
    void insertWithLowercaseTypeViolatesCheckConstraint() {
        assertThrows(DataAccessException.class, () -> repo.insert(user1, null, "Bad", "income"));
    }

    @Test
    void findAllIsSortedCaseInsensitivelyByName() {
        repo.insert(user1, null, "banana", "EXPENSE");
        repo.insert(user1, null, "Cherry", "EXPENSE");
        repo.insert(user1, null, "Apple", "INCOME");
        repo.insert(user1, null, "avocado", "EXPENSE");

        assertEquals(List.of("Apple", "avocado", "banana", "Cherry"), names(repo.findAll(user1)));
    }

    @Test
    void findAllIsScopedToUser() {
        repo.insert(user1, null, "Mine", "EXPENSE");
        repo.insert(user2, null, "Theirs", "EXPENSE");

        assertEquals(List.of("Mine"), names(repo.findAll(user1)));
        assertEquals(List.of("Theirs"), names(repo.findAll(user2)));
    }

    @Test
    void findAllForUserWithoutCategoriesIsEmpty() {
        long user3 = newUser("carol");
        assertTrue(repo.findAll(user3).isEmpty());
    }

    @Test
    void findIsScopedToUser() {
        long id = repo.insert(user1, null, "Mine", "EXPENSE");

        assertTrue(repo.find(user1, id).isPresent());
        assertTrue(repo.find(user2, id).isEmpty());
    }

    @Test
    void findUnknownIdIsEmpty() {
        assertTrue(repo.find(user1, 12345L).isEmpty());
    }

    @Test
    void renameUpdatesName() {
        long id = repo.insert(user1, null, "Old", "EXPENSE");

        assertEquals(1, repo.rename(user1, id, "New"));

        assertEquals("New", repo.find(user1, id).get().name);
    }

    @Test
    void renameOtherUsersCategoryAffectsNothing() {
        long id = repo.insert(user1, null, "Old", "EXPENSE");

        assertEquals(0, repo.rename(user2, id, "Hacked"));

        assertEquals("Old", repo.find(user1, id).get().name);
    }

    @Test
    void renameUnknownIdAffectsNothing() {
        assertEquals(0, repo.rename(user1, 4242L, "X"));
    }

    @Test
    void deleteRemovesCategory() {
        long id = repo.insert(user1, null, "Gone", "EXPENSE");

        assertEquals(1, repo.delete(user1, id));

        assertTrue(repo.find(user1, id).isEmpty());
    }

    @Test
    void deleteCascadesToChildrenAndGrandchildren() {
        long root = repo.insert(user1, null, "Root", "EXPENSE");
        long child = repo.insert(user1, root, "Child", "EXPENSE");
        long grandChild = repo.insert(user1, child, "Grand", "EXPENSE");
        long sibling = repo.insert(user1, null, "Other", "EXPENSE");

        assertEquals(1, repo.delete(user1, root));

        assertTrue(repo.find(user1, child).isEmpty());
        assertTrue(repo.find(user1, grandChild).isEmpty());
        assertEquals(List.of("Other"), names(repo.findAll(user1)));
        assertTrue(repo.find(user1, sibling).isPresent());
    }

    @Test
    void deleteDoesNotRemoveParentOrSiblings() {
        long root = repo.insert(user1, null, "Root", "EXPENSE");
        long a = repo.insert(user1, root, "A", "EXPENSE");
        long b = repo.insert(user1, root, "B", "EXPENSE");

        assertEquals(1, repo.delete(user1, a));

        assertTrue(repo.find(user1, root).isPresent());
        assertTrue(repo.find(user1, b).isPresent());
    }

    @Test
    void deleteOtherUsersCategoryAffectsZeroRows() {
        long id = repo.insert(user1, null, "Mine", "EXPENSE");

        assertEquals(0, repo.delete(user2, id));

        assertTrue(repo.find(user1, id).isPresent());
    }

    @Test
    void sumsByCategoryUsesInclusiveDateBounds() {
        long cat = repo.insert(user1, null, "Food", "EXPENSE");
        txRepo.insert(user1, cat, "2024-01-31", 100, "before");
        txRepo.insert(user1, cat, "2024-02-01", 200, "first day");
        txRepo.insert(user1, cat, "2024-02-15", 300, "middle");
        txRepo.insert(user1, cat, "2024-02-29", 400, "last day");
        txRepo.insert(user1, cat, "2024-03-01", 500, "after");

        Map<Long, Long> sums = repo.sumsByCategory(user1, "2024-02-01", "2024-02-29");

        assertEquals(1, sums.size());
        assertEquals(Long.valueOf(900), sums.get(cat));
    }

    @Test
    void sumsByCategoryGroupsPerCategory() {
        long food = repo.insert(user1, null, "Food", "EXPENSE");
        long pay = repo.insert(user1, null, "Salary", "INCOME");
        txRepo.insert(user1, food, "2024-02-01", 150, null);
        txRepo.insert(user1, food, "2024-02-02", 250, null);
        txRepo.insert(user1, pay, "2024-02-03", 10000, null);

        Map<Long, Long> sums = repo.sumsByCategory(user1, "2024-01-01", "2024-12-31");

        assertEquals(2, sums.size());
        assertEquals(Long.valueOf(400), sums.get(food));
        assertEquals(Long.valueOf(10000), sums.get(pay));
    }

    @Test
    void sumsByCategoryIsIsolatedPerUser() {
        long c1 = repo.insert(user1, null, "Food", "EXPENSE");
        long c2 = repo.insert(user2, null, "Food", "EXPENSE");
        txRepo.insert(user1, c1, "2024-02-01", 111, null);
        txRepo.insert(user2, c2, "2024-02-01", 222, null);

        Map<Long, Long> sums1 = repo.sumsByCategory(user1, "2024-01-01", "2024-12-31");
        Map<Long, Long> sums2 = repo.sumsByCategory(user2, "2024-01-01", "2024-12-31");

        assertEquals(Map.of(c1, 111L), sums1);
        assertEquals(Map.of(c2, 222L), sums2);
    }

    @Test
    void sumsByCategoryEmptyWhenNoTransactionsInRange() {
        long cat = repo.insert(user1, null, "Food", "EXPENSE");
        txRepo.insert(user1, cat, "2024-02-01", 100, null);

        assertTrue(repo.sumsByCategory(user1, "2025-01-01", "2025-12-31").isEmpty());
    }
}
