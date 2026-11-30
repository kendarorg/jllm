package com.example.expenses.integration;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasProperty;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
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
import com.example.expenses.model.Category;
import com.example.expenses.model.Tx;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.TransactionService;
import com.example.expenses.service.UserService;

@SpringBootTest(properties = "spring.datasource.url=jdbc:sqlite:target/it-cat.db?foreign_keys=on")
@AutoConfigureMockMvc
class CategoryFlowTest {

    private static final String HAS_TX_ERROR =
            "Category (or one of its subcategories) has transactions; delete or move them first";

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

    private Category find(AppUser u, String name) {
        return categories.flat(u.getId()).stream().filter(c -> c.name.equals(name)).findFirst().orElse(null);
    }

    private boolean exists(AppUser u, long id) {
        return categories.flat(u.getId()).stream().anyMatch(c -> c.id == id);
    }

    private MockHttpServletRequestBuilder addCategory(AppUser u, String name, String type, Long parentId) {
        MockHttpServletRequestBuilder b = post("/categories").with(user(u)).with(csrf()).param("name", name);
        if (type != null) {
            b.param("type", type);
        }
        if (parentId != null) {
            b.param("parentId", String.valueOf(parentId));
        }
        return b;
    }

    @Test
    void addRootAndChildCategories() throws Exception {
        AppUser u = newUser();
        String rootName = unique("Hobby");
        String childName = unique("Camera");

        mvc.perform(addCategory(u, rootName, "INCOME", null))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attributeCount(0));
        Category root = find(u, rootName);
        assertNotNull(root);
        assertNull(root.parentId);
        assertEquals("INCOME", root.type);

        // the child's own type parameter is ignored: it inherits the parent's type
        mvc.perform(addCategory(u, childName, "EXPENSE", root.id))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attributeCount(0));
        Category child = find(u, childName);
        assertNotNull(child);
        assertEquals(Long.valueOf(root.id), child.parentId);
        assertEquals("INCOME", child.type);
        assertEquals(1, child.depth);
        assertEquals(rootName + " > " + childName, child.path);

        // a child without any type parameter works too
        String grandName = unique("Lens");
        mvc.perform(addCategory(u, grandName, null, child.id)).andExpect(redirectedUrl("/categories"));
        Category grand = find(u, grandName);
        assertEquals("INCOME", grand.type);
        assertEquals(2, grand.depth);

        // the page lists all of them, income root in the income section
        mvc.perform(get("/categories").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(view().name("categories"))
                .andExpect(content().string(containsString(rootName)))
                .andExpect(content().string(containsString(childName)))
                .andExpect(content().string(containsString(grandName)));
    }

    @Test
    void categoryNameIsTrimmedAndEscaped() throws Exception {
        AppUser u = newUser();
        String plain = unique("Padded");
        mvc.perform(addCategory(u, "   " + plain + "  ", "EXPENSE", null)).andExpect(redirectedUrl("/categories"));
        assertNotNull(find(u, plain));

        String evil = unique("evil");
        mvc.perform(addCategory(u, "<i>" + evil + "</i>", "EXPENSE", null)).andExpect(redirectedUrl("/categories"));
        mvc.perform(get("/categories").with(user(u)))
                .andExpect(content().string(containsString("&lt;i&gt;" + evil)))
                .andExpect(content().string(not(containsString("<i>" + evil))));
    }

    @Test
    void invalidCategoryInputGivesFlashError() throws Exception {
        AppUser u = newUser();
        int before = categories.flat(u.getId()).size();

        mvc.perform(addCategory(u, "", "EXPENSE", null))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category name must be 1-60 characters"));
        mvc.perform(addCategory(u, "   ", "EXPENSE", null))
                .andExpect(flash().attribute("error", "Category name must be 1-60 characters"));
        mvc.perform(addCategory(u, "x".repeat(61), "EXPENSE", null))
                .andExpect(flash().attribute("error", "Category name must be 1-60 characters"));
        mvc.perform(addCategory(u, unique("NoType"), null, null))
                .andExpect(flash().attribute("error", "Type must be INCOME or EXPENSE"));
        mvc.perform(addCategory(u, unique("BadType"), "WHATEVER", null))
                .andExpect(flash().attribute("error", "Type must be INCOME or EXPENSE"));
        mvc.perform(addCategory(u, unique("Orphan"), "EXPENSE", 999999999L))
                .andExpect(flash().attribute("error", "Parent category not found"));

        assertEquals(before, categories.flat(u.getId()).size());

        // the flash message is displayed after the redirect
        mvc.perform(get("/categories").with(user(u)).flashAttr("error", "Type must be INCOME or EXPENSE"))
                .andExpect(content().string(containsString("Type must be INCOME or EXPENSE")));
    }

    @Test
    void renameCategory() throws Exception {
        AppUser u = newUser();
        Category groceries = find(u, "Groceries");
        String newName = unique("Supermarket");

        mvc.perform(post("/categories/" + groceries.id + "/rename").with(user(u)).with(csrf())
                .param("name", "  " + newName + " "))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attributeCount(0));

        assertNull(find(u, "Groceries"));
        Category renamed = find(u, newName);
        assertNotNull(renamed);
        assertEquals(groceries.id, renamed.id);
        assertEquals("Food > " + newName, renamed.path);

        mvc.perform(get("/categories").with(user(u)))
                .andExpect(content().string(containsString(newName)))
                .andExpect(content().string(not(containsString(">Groceries<"))));
    }

    @Test
    void renameWithInvalidNameOrUnknownIdFails() throws Exception {
        AppUser u = newUser();
        Category groceries = find(u, "Groceries");

        mvc.perform(post("/categories/" + groceries.id + "/rename").with(user(u)).with(csrf()).param("name", " "))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category name must be 1-60 characters"));
        mvc.perform(post("/categories/999999999/rename").with(user(u)).with(csrf()).param("name", "Whatever"))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category not found"));
        assertNotNull(find(u, "Groceries"));
    }

    @Test
    void deleteIsBlockedWhenCategoryOrDescendantHasTransactions() throws Exception {
        AppUser u = newUser();
        Category food = find(u, "Food");
        Category groceries = find(u, "Groceries");
        transactions.save(u.getId(), null, groceries.id, "2023-01-15", "10", "blocker");

        // the leaf itself
        mvc.perform(post("/categories/" + groceries.id + "/delete").with(user(u)).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", HAS_TX_ERROR));
        // an ancestor of the category with transactions
        mvc.perform(post("/categories/" + food.id + "/delete").with(user(u)).with(csrf()))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", HAS_TX_ERROR));

        assertTrue(exists(u, food.id));
        assertTrue(exists(u, groceries.id));
        assertNotNull(find(u, "Restaurants"));

        // the error is rendered on the page
        mvc.perform(get("/categories").with(user(u)).flashAttr("error", HAS_TX_ERROR))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("has transactions; delete or move them first")));
    }

    @Test
    void deleteWorksAfterTransactionsAreRemoved() throws Exception {
        AppUser u = newUser();
        Category food = find(u, "Food");
        Category groceries = find(u, "Groceries");
        transactions.save(u.getId(), null, groceries.id, "2023-01-15", "10", "temp");
        Tx tx = transactions.search(u.getId(), LocalDate.of(2023, 1, 1), LocalDate.of(2023, 12, 31), null, null)
                .get(0);

        mvc.perform(post("/transactions/" + tx.id + "/delete").with(user(u)).with(csrf()))
                .andExpect(redirectedUrl("/transactions"));
        mvc.perform(post("/categories/" + food.id + "/delete").with(user(u)).with(csrf()))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attributeCount(0));

        assertFalse(exists(u, food.id));
        assertNull(find(u, "Groceries"));
        assertNull(find(u, "Restaurants"));
        // unrelated categories are untouched
        assertNotNull(find(u, "Housing"));
        assertNotNull(find(u, "Salary"));
    }

    @Test
    void deleteEmptyCategoryCascadesToChildren() throws Exception {
        AppUser u = newUser();
        long root = categories.add(u.getId(), null, unique("Root"), "EXPENSE");
        long child = categories.add(u.getId(), root, unique("Child"), "EXPENSE");
        long grand = categories.add(u.getId(), child, unique("Grand"), "EXPENSE");
        long sibling = categories.add(u.getId(), null, unique("Sibling"), "EXPENSE");

        mvc.perform(post("/categories/" + root + "/delete").with(user(u)).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attributeCount(0));

        assertFalse(exists(u, root));
        assertFalse(exists(u, child));
        assertFalse(exists(u, grand));
        assertTrue(exists(u, sibling));
    }

    @Test
    void deleteUnknownCategoryGivesError() throws Exception {
        AppUser u = newUser();
        mvc.perform(post("/categories/999999999/delete").with(user(u)).with(csrf()))
                .andExpect(redirectedUrl("/categories"))
                .andExpect(flash().attribute("error", "Category not found"));
    }

    @Test
    void categoriesPageShowsRolledUpTotals() throws Exception {
        AppUser u = newUser();
        long root = categories.add(u.getId(), null, unique("Pets"), "EXPENSE");
        long dog = categories.add(u.getId(), root, unique("Dog"), "EXPENSE");
        long cat = categories.add(u.getId(), root, unique("Cat"), "EXPENSE");
        long job = categories.add(u.getId(), null, unique("Freelance"), "INCOME");

        // dates in the past: the categories page shows all-time totals
        transactions.save(u.getId(), null, dog, "2020-01-10", "10.50", null);
        transactions.save(u.getId(), null, cat, "2021-06-10", "20.25", null);
        transactions.save(u.getId(), null, root, "2022-07-10", "5", null);
        transactions.save(u.getId(), null, job, "2023-01-10", "77.77", null);

        Category tree = categories.flat(u.getId()).stream().filter(c -> c.id == root).findFirst().get();
        assertEquals(3575, tree.total);
        assertEquals(500, tree.own);

        mvc.perform(get("/categories").with(user(u)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("35.75")))   // root: 10.50 + 20.25 + 5.00
                .andExpect(content().string(containsString("10.50")))   // dog
                .andExpect(content().string(containsString("20.25")))   // cat
                .andExpect(content().string(containsString("77.77")));  // income root

        // a new transaction is reflected immediately
        transactions.save(u.getId(), null, dog, LocalDate.now().toString(), "4.25", null);
        mvc.perform(get("/categories").with(user(u)))
                .andExpect(content().string(containsString("40.00")))
                .andExpect(content().string(containsString("14.75")));
    }

    @Test
    void newTransactionLinkFromCategoryPreselectsCategory() throws Exception {
        AppUser u = newUser();
        long groceries = find(u, "Groceries").id;
        mvc.perform(get("/categories").with(user(u)))
                .andExpect(content().string(containsString("/transactions/new?categoryId=" + groceries)));
        mvc.perform(get("/transactions/new").param("categoryId", String.valueOf(groceries)).with(user(u)))
                .andExpect(status().isOk())
                .andExpect(model().attribute("form", hasProperty("categoryId", is(groceries))));
    }

    @Test
    void seededTreeHasBothTypes() throws Exception {
        AppUser u = newUser();
        List<Category> flat = categories.flat(u.getId());
        assertTrue(flat.stream().anyMatch(c -> c.type.equals("INCOME")));
        assertTrue(flat.stream().anyMatch(c -> c.type.equals("EXPENSE")));
        mvc.perform(get("/categories").with(user(u)))
                .andExpect(content().string(containsString("Expense categories")))
                .andExpect(content().string(containsString("Income categories")))
                .andExpect(content().string(containsString("Dividends")));
    }
}
