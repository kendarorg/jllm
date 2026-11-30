package com.example.expenses.integration;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.authenticated;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.unauthenticated;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.example.expenses.model.AppUser;
import com.example.expenses.service.CategoryService;
import com.example.expenses.service.UserService;

@SpringBootTest(properties = "spring.datasource.url=jdbc:sqlite:target/it-auth.db?foreign_keys=on")
@AutoConfigureMockMvc
class AuthFlowTest {

    private static final String PASSWORD = "secret1";

    @Autowired MockMvc mvc;
    @Autowired UserService users;
    @Autowired CategoryService categories;

    private static String newUsername() {
        return "it" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private void register(String username, String password, String confirm) throws Exception {
        mvc.perform(post("/register").with(csrf())
                .param("username", username).param("password", password).param("confirm", confirm));
    }

    /** Performs a real form login and returns the authenticated session. */
    private MockHttpSession login(String username, String password) throws Exception {
        MvcResult result = mvc.perform(formLogin().user(username).password(password))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"))
                .andExpect(authenticated().withUsername(username.toLowerCase()))
                .andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    @Test
    void registerThenLoginRedirectsToDashboard() throws Exception {
        String name = newUsername();
        mvc.perform(post("/register").with(csrf())
                .param("username", name).param("password", PASSWORD).param("confirm", PASSWORD))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?registered"));

        mvc.perform(get("/login").param("registered", ""))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Account created")));

        MockHttpSession session = login(name, PASSWORD);
        assertTrue(session != null);

        mvc.perform(get("/").session(session))
                .andExpect(status().isOk())
                .andExpect(view().name("dashboard"))
                .andExpect(content().string(containsString("Dashboard")));
        // starter categories were seeded for the new user
        mvc.perform(get("/categories").session(session))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Groceries")))
                .andExpect(content().string(containsString("Salary")));
    }

    @Test
    void usernameIsCaseInsensitive() throws Exception {
        String name = newUsername();
        register(name.toUpperCase(), PASSWORD, PASSWORD);
        // stored lower-cased, login works with any case
        assertEquals(name, users.loadUserByUsername(name).getUsername());
        login(name.toUpperCase(), PASSWORD);
        login(name, PASSWORD);
    }

    @Test
    void wrongPasswordRedirectsToLoginError() throws Exception {
        String name = newUsername();
        users.register(name, PASSWORD, PASSWORD);

        mvc.perform(formLogin().user(name).password("wrong-password"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error"))
                .andExpect(unauthenticated());

        mvc.perform(get("/login").param("error", ""))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Invalid username or password.")));
    }

    @Test
    void unknownUserRedirectsToLoginError() throws Exception {
        mvc.perform(formLogin().user(newUsername()).password(PASSWORD))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error"))
                .andExpect(unauthenticated());
    }

    @Test
    void duplicateUsernameShowsError() throws Exception {
        String name = newUsername();
        users.register(name, PASSWORD, PASSWORD);

        mvc.perform(post("/register").with(csrf())
                .param("username", name).param("password", "another1").param("confirm", "another1"))
                .andExpect(status().isOk())
                .andExpect(view().name("register"))
                .andExpect(model().attribute("error", "Username is already taken"))
                .andExpect(model().attribute("username", name))
                .andExpect(content().string(containsString("Username is already taken")));

        // different case is the same user
        mvc.perform(post("/register").with(csrf())
                .param("username", name.toUpperCase()).param("password", PASSWORD).param("confirm", PASSWORD))
                .andExpect(status().isOk())
                .andExpect(view().name("register"))
                .andExpect(model().attribute("error", "Username is already taken"));

        // the original password still works, the second one was not stored
        login(name, PASSWORD);
        mvc.perform(formLogin().user(name).password("another1"))
                .andExpect(redirectedUrl("/login?error"));
    }

    @Test
    void shortPasswordIsRejected() throws Exception {
        String name = newUsername();
        mvc.perform(post("/register").with(csrf())
                .param("username", name).param("password", "123").param("confirm", "123"))
                .andExpect(status().isOk())
                .andExpect(view().name("register"))
                .andExpect(model().attribute("error", "Password must be 6-72 characters"))
                .andExpect(content().string(containsString("Password must be 6-72 characters")));
        assertThrows(UsernameNotFoundException.class, () -> users.loadUserByUsername(name));
    }

    @Test
    void passwordMismatchIsRejected() throws Exception {
        String name = newUsername();
        mvc.perform(post("/register").with(csrf())
                .param("username", name).param("password", PASSWORD).param("confirm", "different1"))
                .andExpect(status().isOk())
                .andExpect(view().name("register"))
                .andExpect(model().attribute("error", "Passwords do not match"))
                .andExpect(content().string(containsString("Passwords do not match")));
        assertThrows(UsernameNotFoundException.class, () -> users.loadUserByUsername(name));
    }

    @Test
    void invalidUsernameIsRejected() throws Exception {
        for (String bad : new String[] {"ab", "has space", "bad/name", "x".repeat(31)}) {
            mvc.perform(post("/register").with(csrf())
                    .param("username", bad).param("password", PASSWORD).param("confirm", PASSWORD))
                    .andExpect(status().isOk())
                    .andExpect(view().name("register"))
                    .andExpect(model().attributeExists("error"));
        }
    }

    @Test
    void logoutEndsSession() throws Exception {
        String name = newUsername();
        users.register(name, PASSWORD, PASSWORD);
        MockHttpSession session = login(name, PASSWORD);

        mvc.perform(get("/transactions").session(session)).andExpect(status().isOk());

        mvc.perform(post("/logout").with(csrf()).session(session))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?logout"));

        mvc.perform(get("/login").param("logout", ""))
                .andExpect(content().string(containsString("You have been logged out.")));

        // the old session no longer grants access
        mvc.perform(get("/transactions").session(session))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    void logoutRequiresCsrfToken() throws Exception {
        String name = newUsername();
        users.register(name, PASSWORD, PASSWORD);
        MockHttpSession session = login(name, PASSWORD);

        mvc.perform(post("/logout").session(session)).andExpect(status().isForbidden());
        // still logged in
        mvc.perform(get("/").session(session)).andExpect(status().isOk());
    }

    @Test
    void protectedPagesRequireAuthentication() throws Exception {
        String[] urls = {"/", "/transactions", "/transactions/new", "/transactions/1/edit", "/categories",
                "/api/stats/monthly", "/api/stats/by-category?type=EXPENSE"};
        for (String url : urls) {
            mvc.perform(get(url))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrlPattern("**/login"));
        }
        // POSTs with a valid CSRF token still need a login
        mvc.perform(post("/transactions/1/delete").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
        mvc.perform(post("/categories").with(csrf()).param("name", "x").param("type", "EXPENSE"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    void publicPagesAreAccessibleWithoutLogin() throws Exception {
        mvc.perform(get("/login")).andExpect(status().isOk()).andExpect(view().name("login"));
        mvc.perform(get("/register")).andExpect(status().isOk()).andExpect(view().name("register"));
        mvc.perform(get("/css/app.css")).andExpect(status().isOk());
        mvc.perform(get("/js/dashboard.js")).andExpect(status().isOk());
    }

    @Test
    void postsRequireCsrfToken() throws Exception {
        String name = newUsername();
        long id = users.register(name, PASSWORD, PASSWORD);
        AppUser appUser = (AppUser) users.loadUserByUsername(name);
        long catId = categories.flat(id).get(0).id;

        // anonymous endpoints
        mvc.perform(post("/register").param("username", newUsername())
                .param("password", PASSWORD).param("confirm", PASSWORD))
                .andExpect(status().isForbidden());
        mvc.perform(post("/login").param("username", name).param("password", PASSWORD))
                .andExpect(status().isForbidden());
        mvc.perform(post("/register").with(csrf().useInvalidToken()).param("username", newUsername())
                .param("password", PASSWORD).param("confirm", PASSWORD))
                .andExpect(status().isForbidden());

        // authenticated endpoints
        mvc.perform(post("/transactions/save").with(user(appUser))
                .param("categoryId", String.valueOf(catId)).param("date", "2023-01-01").param("amount", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/transactions/1/delete").with(user(appUser))).andExpect(status().isForbidden());
        mvc.perform(post("/categories").with(user(appUser)).param("name", "NoCsrf").param("type", "EXPENSE"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/categories/" + catId + "/delete").with(user(appUser)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/categories/" + catId + "/rename").with(user(appUser))
                .with(csrf().useInvalidToken()).param("name", "X"))
                .andExpect(status().isForbidden());

        assertTrue(categories.flat(id).stream().noneMatch(c -> c.name.equals("NoCsrf")));
        assertEquals(1, categories.flat(id).stream().filter(c -> c.id == catId).count());
    }
}
