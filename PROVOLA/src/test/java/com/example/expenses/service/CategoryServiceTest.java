package com.example.expenses.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.example.expenses.model.Category;
import com.example.expenses.repo.CategoryRepository;
import com.example.expenses.repo.TransactionRepository;

@ExtendWith(MockitoExtension.class)
class CategoryServiceTest {

    private static final long USER = 1L;

    @Mock
    CategoryRepository categories;
    @Mock
    TransactionRepository transactions;

    CategoryService service;

    @BeforeEach
    void setUp() {
        service = new CategoryService(categories, transactions);
    }

    private static Category cat(long id, Long parentId, String name, String type) {
        Category c = new Category();
        c.id = id;
        c.parentId = parentId;
        c.name = name;
        c.type = type;
        return c;
    }

    /** Food(1) > Groceries(2) > Organic(3), Food > Restaurants(4); Salary(5, income). */
    private List<Category> sampleCategories() {
        return new ArrayList<>(Arrays.asList(
                cat(1, null, "Food", "EXPENSE"),
                cat(2, 1L, "Groceries", "EXPENSE"),
                cat(3, 2L, "Organic", "EXPENSE"),
                cat(4, 1L, "Restaurants", "EXPENSE"),
                cat(5, null, "Salary", "INCOME")));
    }

    private Category byName(List<Category> list, String name) {
        return list.stream().filter(c -> c.name.equals(name)).findFirst().orElseThrow(AssertionError::new);
    }

    // ---------- tree ----------

    @Test
    void tree_putsIncomeRootsBeforeExpenseRoots() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, "2024-01-01", "2024-12-31")).thenReturn(Collections.emptyMap());

        List<Category> roots = service.tree(USER, "2024-01-01", "2024-12-31");

        assertThat(roots).extracting(c -> c.name).containsExactly("Salary", "Food");
        assertThat(roots).extracting(c -> c.type).containsExactly("INCOME", "EXPENSE");
    }

    @Test
    void tree_keepsNameOrderAmongRootsOfTheSameType() {
        when(categories.findAll(USER)).thenReturn(new ArrayList<>(Arrays.asList(
                cat(1, null, "Alpha", "EXPENSE"),
                cat(2, null, "Beta", "INCOME"),
                cat(3, null, "Gamma", "EXPENSE"),
                cat(4, null, "Delta", "INCOME"))));
        when(categories.sumsByCategory(USER, "a", "b")).thenReturn(Collections.emptyMap());

        List<Category> roots = service.tree(USER, "a", "b");

        assertThat(roots).extracting(c -> c.name).containsExactly("Beta", "Delta", "Alpha", "Gamma");
    }

    @Test
    void tree_nestsChildrenUnderTheirParents() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, "f", "t")).thenReturn(Collections.emptyMap());

        List<Category> roots = service.tree(USER, "f", "t");

        Category food = byName(roots, "Food");
        assertThat(food.children).extracting(c -> c.name).containsExactly("Groceries", "Restaurants");
        Category groceries = food.children.get(0);
        assertThat(groceries.children).extracting(c -> c.name).containsExactly("Organic");
        assertThat(groceries.children.get(0).children).isEmpty();
        assertThat(byName(roots, "Salary").children).isEmpty();
    }

    @Test
    void tree_setsDepthAndPath() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, "f", "t")).thenReturn(Collections.emptyMap());

        List<Category> roots = service.tree(USER, "f", "t");

        Category food = byName(roots, "Food");
        Category groceries = food.children.get(0);
        Category organic = groceries.children.get(0);
        assertThat(food.depth).isEqualTo(0);
        assertThat(food.path).isEqualTo("Food");
        assertThat(groceries.depth).isEqualTo(1);
        assertThat(groceries.path).isEqualTo("Food > Groceries");
        assertThat(organic.depth).isEqualTo(2);
        assertThat(organic.path).isEqualTo("Food > Groceries > Organic");
    }

    @Test
    void tree_rollsUpOwnAndTotalAmounts() {
        Map<Long, Long> sums = new HashMap<>();
        sums.put(1L, 100L);
        sums.put(2L, 200L);
        sums.put(3L, 50L);
        sums.put(4L, 25L);
        sums.put(5L, 999L);
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, "f", "t")).thenReturn(sums);

        List<Category> roots = service.tree(USER, "f", "t");

        Category food = byName(roots, "Food");
        Category groceries = food.children.get(0);
        Category organic = groceries.children.get(0);
        Category restaurants = food.children.get(1);
        assertThat(organic.own).isEqualTo(50);
        assertThat(organic.total).isEqualTo(50);
        assertThat(groceries.own).isEqualTo(200);
        assertThat(groceries.total).isEqualTo(250);
        assertThat(restaurants.total).isEqualTo(25);
        assertThat(food.own).isEqualTo(100);
        assertThat(food.total).isEqualTo(375);
        assertThat(byName(roots, "Salary").total).isEqualTo(999);
    }

    @Test
    void tree_categoriesWithoutSumsHaveZeroOwnAndTotal() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, "f", "t")).thenReturn(Collections.singletonMap(3L, 10L));

        List<Category> roots = service.tree(USER, "f", "t");

        Category food = byName(roots, "Food");
        assertThat(food.own).isZero();
        assertThat(food.total).isEqualTo(10);
        assertThat(food.children.get(1).total).isZero();
    }

    @Test
    void tree_nullBoundsAreReplacedByMinAndMaxDates() {
        when(categories.findAll(USER)).thenReturn(new ArrayList<>());
        when(categories.sumsByCategory(USER, "0000-01-01", "9999-12-31")).thenReturn(Collections.emptyMap());

        List<Category> roots = service.tree(USER, null, null);

        assertThat(roots).isEmpty();
        verify(categories).sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE);
    }

    @Test
    void tree_onlyOneNullBoundIsReplaced() {
        when(categories.findAll(USER)).thenReturn(new ArrayList<>());
        when(categories.sumsByCategory(USER, "2024-01-01", "9999-12-31")).thenReturn(Collections.emptyMap());

        service.tree(USER, "2024-01-01", null);

        verify(categories).sumsByCategory(USER, "2024-01-01", "9999-12-31");
    }

    @Test
    void tree_categoryWithUnknownParentBecomesRoot() {
        when(categories.findAll(USER)).thenReturn(new ArrayList<>(Arrays.asList(
                cat(1, 99L, "Orphan", "EXPENSE"))));
        when(categories.sumsByCategory(USER, "f", "t")).thenReturn(Collections.emptyMap());

        List<Category> roots = service.tree(USER, "f", "t");

        assertThat(roots).extracting(c -> c.name).containsExactly("Orphan");
        assertThat(roots.get(0).depth).isEqualTo(0);
        assertThat(roots.get(0).path).isEqualTo("Orphan");
    }

    // ---------- flatten / flat ----------

    @Test
    void flatten_returnsDepthFirstList() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, "f", "t")).thenReturn(Collections.emptyMap());
        List<Category> roots = service.tree(USER, "f", "t");

        List<Category> flat = service.flatten(roots);

        assertThat(flat).extracting(c -> c.name)
                .containsExactly("Salary", "Food", "Groceries", "Organic", "Restaurants");
    }

    @Test
    void flatten_ofEmptyForestIsEmpty() {
        assertThat(service.flatten(Collections.emptyList())).isEmpty();
    }

    @Test
    void flat_usesUnboundedTreeAndFlattensIt() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE))
                .thenReturn(Collections.emptyMap());

        List<Category> flat = service.flat(USER);

        assertThat(flat).extracting(c -> c.id).containsExactly(5L, 1L, 2L, 3L, 4L);
    }

    // ---------- subtreeIds ----------

    @Test
    void subtreeIds_containsCategoryAndAllDescendants() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE))
                .thenReturn(Collections.emptyMap());

        Set<Long> ids = service.subtreeIds(USER, 1);

        assertThat(ids).containsExactlyInAnyOrder(1L, 2L, 3L, 4L);
    }

    @Test
    void subtreeIds_ofLeafIsJustItself() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE))
                .thenReturn(Collections.emptyMap());

        assertThat(service.subtreeIds(USER, 3)).containsExactly(3L);
    }

    @Test
    void subtreeIds_ofMiddleNodeExcludesSiblingsAndParent() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE))
                .thenReturn(Collections.emptyMap());

        assertThat(service.subtreeIds(USER, 2)).containsExactlyInAnyOrder(2L, 3L);
    }

    @Test
    void subtreeIds_ofUnknownCategoryIsEmpty() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE))
                .thenReturn(Collections.emptyMap());

        assertThat(service.subtreeIds(USER, 42)).isEmpty();
    }

    // ---------- add ----------

    @Test
    void add_rootCategoryInsertsWithGivenType() {
        when(categories.insert(USER, null, "Food", "EXPENSE")).thenReturn(10L);

        long id = service.add(USER, null, "Food", "EXPENSE");

        assertThat(id).isEqualTo(10L);
        verify(categories, never()).find(anyLong(), anyLong());
    }

    @Test
    void add_incomeRootIsAccepted() {
        when(categories.insert(USER, null, "Work", "INCOME")).thenReturn(11L);

        assertThat(service.add(USER, null, "Work", "INCOME")).isEqualTo(11L);
    }

    @Test
    void add_childInheritsParentsTypeIgnoringRequestedType() {
        when(categories.find(USER, 5L)).thenReturn(Optional.of(cat(5, null, "Work", "INCOME")));
        when(categories.insert(USER, 5L, "Salary", "INCOME")).thenReturn(12L);

        long id = service.add(USER, 5L, "Salary", "EXPENSE");

        assertThat(id).isEqualTo(12L);
        verify(categories).insert(USER, 5L, "Salary", "INCOME");
    }

    @Test
    void add_childWithInvalidTypeStillWorksBecauseParentTypeWins() {
        when(categories.find(USER, 5L)).thenReturn(Optional.of(cat(5, null, "Food", "EXPENSE")));
        when(categories.insert(USER, 5L, "Fruit", "EXPENSE")).thenReturn(13L);

        assertThat(service.add(USER, 5L, "Fruit", "garbage")).isEqualTo(13L);
    }

    @Test
    void add_unknownParentIsRejected() {
        when(categories.find(USER, 99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.add(USER, 99L, "Child", "EXPENSE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Parent category not found");
        verify(categories, never()).insert(anyLong(), any(), anyString(), anyString());
    }

    @Test
    void add_invalidTypeForRootIsRejected() {
        assertThatThrownBy(() -> service.add(USER, null, "Food", "SAVINGS"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Type must be INCOME or EXPENSE");
        verifyNoInteractions(categories);
    }

    @Test
    void add_nullTypeForRootIsRejected() {
        assertThatThrownBy(() -> service.add(USER, null, "Food", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Type must be INCOME or EXPENSE");
    }

    @Test
    void add_typeIsCaseSensitive() {
        assertThatThrownBy(() -> service.add(USER, null, "Food", "expense"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Type must be INCOME or EXPENSE");
    }

    @Test
    void add_trimsName() {
        when(categories.insert(USER, null, "Food", "EXPENSE")).thenReturn(1L);

        service.add(USER, null, "   Food \t", "EXPENSE");

        verify(categories).insert(USER, null, "Food", "EXPENSE");
    }

    @Test
    void add_blankNameIsRejected() {
        assertThatThrownBy(() -> service.add(USER, null, "   ", "EXPENSE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Category name must be 1-60 characters");
        verifyNoInteractions(categories);
    }

    @Test
    void add_emptyNameIsRejected() {
        assertThatThrownBy(() -> service.add(USER, null, "", "EXPENSE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Category name must be 1-60 characters");
    }

    @Test
    void add_nullNameIsRejected() {
        assertThatThrownBy(() -> service.add(USER, null, null, "EXPENSE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Category name must be 1-60 characters");
    }

    @Test
    void add_nameOf61CharactersIsRejected() {
        String tooLong = "a".repeat(61);

        assertThatThrownBy(() -> service.add(USER, null, tooLong, "EXPENSE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Category name must be 1-60 characters");
        verifyNoInteractions(categories);
    }

    @Test
    void add_nameOfExactly60CharactersIsAccepted() {
        String max = "a".repeat(60);
        when(categories.insert(USER, null, max, "EXPENSE")).thenReturn(3L);

        assertThat(service.add(USER, null, max, "EXPENSE")).isEqualTo(3L);
    }

    @Test
    void add_lengthLimitAppliesAfterTrimming() {
        String padded = "  " + "a".repeat(60) + "  ";
        when(categories.insert(USER, null, "a".repeat(60), "INCOME")).thenReturn(4L);

        assertThat(service.add(USER, null, padded, "INCOME")).isEqualTo(4L);
    }

    // ---------- rename ----------

    @Test
    void rename_trimsNameAndDelegates() {
        when(categories.rename(USER, 7L, "New name")).thenReturn(1);

        service.rename(USER, 7L, "  New name ");

        verify(categories).rename(USER, 7L, "New name");
    }

    @Test
    void rename_notFoundThrows() {
        when(categories.rename(USER, 7L, "Name")).thenReturn(0);

        assertThatThrownBy(() -> service.rename(USER, 7L, "Name"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Category not found");
    }

    @Test
    void rename_invalidNameIsRejectedBeforeTouchingTheRepository() {
        assertThatThrownBy(() -> service.rename(USER, 7L, " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Category name must be 1-60 characters");
        verifyNoInteractions(categories);
    }

    @Test
    void rename_tooLongNameIsRejected() {
        String tooLong = "x".repeat(61);

        assertThatThrownBy(() -> service.rename(USER, 7L, tooLong))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Category name must be 1-60 characters");
    }

    // ---------- delete ----------

    @Test
    void delete_notFoundThrowsAndDeletesNothing() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE))
                .thenReturn(Collections.emptyMap());

        assertThatThrownBy(() -> service.delete(USER, 42L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Category not found");
        verify(categories, never()).delete(anyLong(), anyLong());
        verifyNoInteractions(transactions);
    }

    @Test
    void delete_isBlockedWhenCategoryOrSubcategoriesHaveTransactions() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE))
                .thenReturn(Collections.emptyMap());
        Set<Long> expectedIds = new LinkedHashSet<>(Arrays.asList(1L, 2L, 3L, 4L));
        when(transactions.countInCategories(eq(USER), eq(expectedIds))).thenReturn(2L);

        assertThatThrownBy(() -> service.delete(USER, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has transactions");
        verify(categories, never()).delete(anyLong(), anyLong());
    }

    @Test
    void delete_succeedsWhenNoTransactionsExist() {
        when(categories.findAll(USER)).thenReturn(sampleCategories());
        when(categories.sumsByCategory(USER, CategoryService.MIN_DATE, CategoryService.MAX_DATE))
                .thenReturn(Collections.emptyMap());
        Set<Long> expectedIds = new LinkedHashSet<>(Arrays.asList(2L, 3L));
        when(transactions.countInCategories(eq(USER), eq(expectedIds))).thenReturn(0L);

        service.delete(USER, 2L);

        verify(categories).delete(USER, 2L);
    }

    // ---------- seedDefaults ----------

    @Test
    void seedDefaults_createsIncomeAndExpenseRootsWithChildren() {
        AtomicLong nextId = new AtomicLong(100);
        Map<Long, Category> store = new HashMap<>();
        when(categories.insert(anyLong(), any(), anyString(), anyString())).thenAnswer(inv -> {
            long id = nextId.getAndIncrement();
            store.put(id, cat(id, inv.getArgument(1), inv.getArgument(2), inv.getArgument(3)));
            return id;
        });
        when(categories.find(anyLong(), anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(store.get(inv.<Long>getArgument(1))));

        service.seedDefaults(USER);

        // Roots (parent == null)
        verify(categories).insert(USER, null, "Food", "EXPENSE");
        verify(categories).insert(USER, null, "Housing", "EXPENSE");
        verify(categories).insert(USER, null, "Transport", "EXPENSE");
        verify(categories).insert(USER, null, "Health", "EXPENSE");
        verify(categories).insert(USER, null, "Entertainment", "EXPENSE");
        verify(categories).insert(USER, null, "Other expenses", "EXPENSE");
        verify(categories).insert(USER, null, "Work", "INCOME");
        verify(categories).insert(USER, null, "Investments", "INCOME");
        verify(categories).insert(USER, null, "Other income", "INCOME");
        verify(categories, times(9)).insert(eq(USER), isNull(), anyString(), anyString());

        // Children are attached to the ids returned for their parents (Food = 100, Work = 112)
        verify(categories).insert(USER, 100L, "Groceries", "EXPENSE");
        verify(categories).insert(USER, 100L, "Restaurants", "EXPENSE");
        verify(categories).insert(USER, 112L, "Salary", "INCOME");
        verify(categories).insert(USER, 112L, "Bonus", "INCOME");
    }

    @Test
    void seedDefaults_createsTwelveExpenseAndSevenIncomeCategoriesAllForTheUser() {
        AtomicLong nextId = new AtomicLong(1);
        Map<Long, Category> store = new HashMap<>();
        when(categories.insert(anyLong(), any(), anyString(), anyString())).thenAnswer(inv -> {
            long id = nextId.getAndIncrement();
            store.put(id, cat(id, inv.getArgument(1), inv.getArgument(2), inv.getArgument(3)));
            return id;
        });
        when(categories.find(anyLong(), anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(store.get(inv.<Long>getArgument(1))));

        service.seedDefaults(77L);

        ArgumentCaptor<Long> users = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<String> types = ArgumentCaptor.forClass(String.class);
        verify(categories, times(19)).insert(users.capture(), any(), anyString(), types.capture());
        assertThat(users.getAllValues()).containsOnly(77L);
        List<String> typeValues = types.getAllValues();
        assertThat(typeValues.stream().filter("EXPENSE"::equals).count()).isEqualTo(12);
        assertThat(typeValues.stream().filter("INCOME"::equals).count()).isEqualTo(7);
        assertThat(typeValues.stream().collect(Collectors.toSet())).containsExactlyInAnyOrder("EXPENSE", "INCOME");
    }
}
