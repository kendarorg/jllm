package com.example.expenses.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.example.expenses.model.Category;
import com.example.expenses.model.Tx;
import com.example.expenses.repo.CategoryRepository;
import com.example.expenses.repo.TransactionRepository;

@ExtendWith(MockitoExtension.class)
class TransactionServiceTest {

    private static final long USER = 1L;
    private static final long CAT = 5L;

    @Mock
    TransactionRepository transactions;
    @Mock
    CategoryRepository categories;
    @Mock
    CategoryService categoryService;

    TransactionService service;

    @BeforeEach
    void setUp() {
        service = new TransactionService(transactions, categories, categoryService);
    }

    private void categoryExists() {
        when(categories.find(USER, CAT)).thenReturn(Optional.of(new Category()));
    }

    private static Tx tx(long id, long categoryId, String categoryName) {
        Tx t = new Tx();
        t.id = id;
        t.categoryId = categoryId;
        t.categoryName = categoryName;
        return t;
    }

    private static Category cat(long id, String path) {
        Category c = new Category();
        c.id = id;
        c.name = path;
        c.path = path;
        return c;
    }

    // ---------- parseAmount ----------

    @ParameterizedTest
    @CsvSource({
            "10.50, 1050",
            "10.5, 1050",
            "1000, 100000",
            "0.01, 1",
            "0.10, 10",
            "1.500, 150",
            "1.00, 100",
            "  7  , 700",
            "999999999.99, 99999999999",
            "+5, 500",
            "1e2, 10000"
    })
    void parseAmount_acceptsValidAmounts(String text, long expectedCents) {
        assertThat(TransactionService.parseAmount(text)).isEqualTo(expectedCents);
    }

    @Test
    void parseAmount_acceptsCommaDecimalSeparator() {
        assertThat(TransactionService.parseAmount("20,25")).isEqualTo(2025L);
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "0.00", "0,0" })
    void parseAmount_rejectsZero(String text) {
        assertThatThrownBy(() -> TransactionService.parseAmount(text))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Amount must be greater than zero");
    }

    @ParameterizedTest
    @ValueSource(strings = { "-1", "-0.01", "-1000" })
    void parseAmount_rejectsNegative(String text) {
        assertThatThrownBy(() -> TransactionService.parseAmount(text))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Amount must be greater than zero");
    }

    @ParameterizedTest
    @ValueSource(strings = { "abc", "12abc", "1.2.3", "1,000.50", "", "   ", "$5", "NaN" })
    void parseAmount_rejectsNonNumericText(String text) {
        assertThatThrownBy(() -> TransactionService.parseAmount(text))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid amount");
    }

    @ParameterizedTest
    @NullSource
    void parseAmount_rejectsNull(String text) {
        assertThatThrownBy(() -> TransactionService.parseAmount(text))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid amount");
    }

    @ParameterizedTest
    @ValueSource(strings = { "1.234", "0.001", "10.505", "1,2345" })
    void parseAmount_rejectsMoreThanTwoDecimals(String text) {
        assertThatThrownBy(() -> TransactionService.parseAmount(text))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Amount can have at most 2 decimal places");
    }

    @ParameterizedTest
    @ValueSource(strings = { "1000000000", "1000000000.00", "5000000000", "1e12" })
    void parseAmount_rejectsOneBillionOrMore(String text) {
        assertThatThrownBy(() -> TransactionService.parseAmount(text))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Amount is too large");
    }

    // ---------- save: validation ----------

    @Test
    void save_nullCategoryIsRejected() {
        assertThatThrownBy(() -> service.save(USER, null, null, "2024-01-31", "10", "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Choose a category");
        verifyNoInteractions(transactions);
    }

    @Test
    void save_unknownCategoryIsRejected() {
        when(categories.find(USER, 99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.save(USER, null, 99L, "2024-01-31", "10", "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Choose a category");
        verifyNoInteractions(transactions);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "  ", "2024-13-01", "2024-02-30", "31/01/2024", "yesterday", "2024-1-5" })
    void save_invalidDateIsRejected(String date) {
        categoryExists();

        assertThatThrownBy(() -> service.save(USER, null, CAT, date, "10", "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid date");
        verifyNoInteractions(transactions);
    }

    @Test
    void save_nullDateIsRejected() {
        categoryExists();

        assertThatThrownBy(() -> service.save(USER, null, CAT, null, "10", "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid date");
    }

    @Test
    void save_invalidAmountIsRejectedAndNothingIsStored() {
        categoryExists();

        assertThatThrownBy(() -> service.save(USER, null, CAT, "2024-01-31", "abc", "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid amount");
        verifyNoInteractions(transactions);
    }

    @Test
    void save_descriptionLongerThan200IsRejected() {
        categoryExists();
        String tooLong = "d".repeat(201);

        assertThatThrownBy(() -> service.save(USER, null, CAT, "2024-01-31", "10", tooLong))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Description is too long (max 200 characters)");
        verifyNoInteractions(transactions);
    }

    @Test
    void save_descriptionOfExactly200IsAccepted() {
        categoryExists();
        String max = "d".repeat(200);

        service.save(USER, null, CAT, "2024-01-31", "10", max);

        verify(transactions).insert(USER, CAT, "2024-01-31", 1000L, max);
    }

    @Test
    void save_descriptionLengthIsCheckedAfterTrimming() {
        categoryExists();
        String padded = "  " + "d".repeat(200) + "  ";

        service.save(USER, null, CAT, "2024-01-31", "10", padded);

        verify(transactions).insert(USER, CAT, "2024-01-31", 1000L, "d".repeat(200));
    }

    // ---------- save: create / update ----------

    @Test
    void save_withoutIdCreatesTransaction() {
        categoryExists();

        service.save(USER, null, CAT, "2024-01-31", "10.50", "Lunch");

        verify(transactions).insert(USER, CAT, "2024-01-31", 1050L, "Lunch");
        verify(transactions, never()).update(anyLong(), anyLong(), anyLong(), anyString(), anyLong(), anyString());
    }

    @Test
    void save_acceptsCommaAmountAndTrimsDate() {
        categoryExists();

        service.save(USER, null, CAT, " 2024-02-29 ", "20,25", "Fuel");

        verify(transactions).insert(USER, CAT, "2024-02-29", 2025L, "Fuel");
    }

    @Test
    void save_trimsDescription() {
        categoryExists();

        service.save(USER, null, CAT, "2024-01-31", "1", "  Coffee  ");

        verify(transactions).insert(USER, CAT, "2024-01-31", 100L, "Coffee");
    }

    @Test
    void save_blankDescriptionBecomesNull() {
        categoryExists();

        service.save(USER, null, CAT, "2024-01-31", "1", "   ");

        verify(transactions).insert(USER, CAT, "2024-01-31", 100L, null);
    }

    @Test
    void save_emptyDescriptionBecomesNull() {
        categoryExists();

        service.save(USER, null, CAT, "2024-01-31", "1", "");

        verify(transactions).insert(USER, CAT, "2024-01-31", 100L, null);
    }

    @Test
    void save_nullDescriptionStaysNull() {
        categoryExists();

        service.save(USER, null, CAT, "2024-01-31", "1", null);

        verify(transactions).insert(USER, CAT, "2024-01-31", 100L, null);
    }

    @Test
    void save_withIdUpdatesTransaction() {
        categoryExists();
        when(transactions.update(USER, 9L, CAT, "2024-01-31", 1050L, "Lunch")).thenReturn(1);

        service.save(USER, 9L, CAT, "2024-01-31", "10.50", "Lunch");

        verify(transactions).update(USER, 9L, CAT, "2024-01-31", 1050L, "Lunch");
        verify(transactions, never()).insert(anyLong(), anyLong(), anyString(), anyLong(), anyString());
    }

    @Test
    void save_updateOfMissingTransactionThrows() {
        categoryExists();
        when(transactions.update(USER, 9L, CAT, "2024-01-31", 1050L, null)).thenReturn(0);

        assertThatThrownBy(() -> service.save(USER, 9L, CAT, "2024-01-31", "10.50", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Transaction not found");
        verify(transactions, never()).insert(anyLong(), anyLong(), anyString(), anyLong(), anyString());
    }

    // ---------- search ----------

    @Test
    void search_fillsCategoryPathFromCategoryTree() {
        LocalDate from = LocalDate.of(2024, 1, 1);
        LocalDate to = LocalDate.of(2024, 1, 31);
        List<Tx> found = new ArrayList<>(Arrays.asList(tx(1, 2, "Groceries"), tx(2, 3, "Salary")));
        when(transactions.search(USER, "2024-01-01", "2024-01-31", null, null)).thenReturn(found);
        when(categoryService.flat(USER)).thenReturn(Arrays.asList(
                cat(2, "Food > Groceries"), cat(3, "Salary")));

        List<Tx> result = service.search(USER, from, to, null, null);

        assertThat(result).hasSize(2);
        assertThat(result.get(0).categoryPath).isEqualTo("Food > Groceries");
        assertThat(result.get(1).categoryPath).isEqualTo("Salary");
    }

    @Test
    void search_fallsBackToCategoryNameWhenPathUnknown() {
        List<Tx> found = new ArrayList<>(Collections.singletonList(tx(1, 77, "Mystery")));
        when(transactions.search(USER, "2024-01-01", "2024-01-31", null, null)).thenReturn(found);
        when(categoryService.flat(USER)).thenReturn(Collections.singletonList(cat(2, "Food")));

        List<Tx> result = service.search(USER, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31), null, null);

        assertThat(result.get(0).categoryPath).isEqualTo("Mystery");
    }

    @Test
    void search_withoutCategoryDoesNotComputeSubtree() {
        when(transactions.search(USER, "2024-01-01", "2024-01-31", "EXPENSE", null))
                .thenReturn(new ArrayList<>());
        when(categoryService.flat(USER)).thenReturn(Collections.emptyList());

        List<Tx> result = service.search(USER, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 31), "EXPENSE", null);

        assertThat(result).isEmpty();
        verify(categoryService, never()).subtreeIds(anyLong(), anyLong());
    }

    @Test
    void search_passesSubtreeIdsOfCategoryToRepository() {
        Set<Long> ids = new LinkedHashSet<>(Arrays.asList(1L, 2L, 3L));
        when(categoryService.subtreeIds(USER, 1L)).thenReturn(ids);
        when(transactions.search(USER, "2024-03-01", "2024-03-31", "INCOME", ids)).thenReturn(new ArrayList<>());
        when(categoryService.flat(USER)).thenReturn(Collections.emptyList());

        service.search(USER, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 31), "INCOME", 1L);

        verify(transactions).search(USER, "2024-03-01", "2024-03-31", "INCOME", ids);
    }

    @Test
    void search_withUnknownCategoryPassesEmptyIdSet() {
        when(categoryService.subtreeIds(USER, 42L)).thenReturn(Collections.emptySet());
        when(transactions.search(eq(USER), anyString(), anyString(), isNull(), eq(Collections.<Long>emptySet())))
                .thenReturn(new ArrayList<>());
        when(categoryService.flat(USER)).thenReturn(Collections.emptyList());

        List<Tx> result = service.search(USER, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 31), null, 42L);

        assertThat(result).isEmpty();
    }

    // ---------- get / delete ----------

    @Test
    void get_returnsTransactionWhenFound() {
        Tx t = tx(4, 2, "Groceries");
        when(transactions.find(USER, 4L)).thenReturn(Optional.of(t));

        assertThat(service.get(USER, 4L)).isSameAs(t);
    }

    @Test
    void get_returnsNullWhenMissing() {
        when(transactions.find(USER, 4L)).thenReturn(Optional.empty());

        assertThat(service.get(USER, 4L)).isNull();
    }

    @Test
    void delete_delegatesToRepository() {
        service.delete(USER, 4L);

        verify(transactions).delete(USER, 4L);
    }
}
