package com.example.expenses.web;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import com.example.expenses.config.Fmt;
import com.example.expenses.config.SecurityConfig;
import com.example.expenses.model.AppUser;
import com.example.expenses.service.UserService;

@WebMvcTest(AuthController.class)
@Import({ SecurityConfig.class, Fmt.class })
class AuthControllerTest {

    @Autowired
    MockMvc mvc;

    @MockBean
    UserService users;

    @Test
    void loginPageIsPublic() throws Exception {
        mvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(view().name("login"))
                .andExpect(content().string(containsString("Log in")));
    }

    @Test
    void loginPageShowsRegisteredMessage() throws Exception {
        mvc.perform(get("/login").param("registered", ""))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Account created")));
    }

    @Test
    void registerPageIsPublic() throws Exception {
        mvc.perform(get("/register"))
                .andExpect(status().isOk())
                .andExpect(view().name("register"))
                .andExpect(content().string(containsString("Create account")));
    }

    @Test
    void protectedPageRedirectsToLogin() throws Exception {
        mvc.perform(get("/some-protected-page"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    void registerSuccessRedirectsToLogin() throws Exception {
        mvc.perform(post("/register").with(csrf())
                .param("username", "bob")
                .param("password", "secret1")
                .param("confirm", "secret1"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/login?registered"));
        verify(users).register("bob", "secret1", "secret1");
    }

    @Test
    void registerFailureRerendersFormWithErrorAndUsername() throws Exception {
        doThrow(new IllegalArgumentException("Passwords do not match"))
                .when(users).register(anyString(), anyString(), anyString());

        mvc.perform(post("/register").with(csrf())
                .param("username", "bob")
                .param("password", "secret1")
                .param("confirm", "other12"))
                .andExpect(status().isOk())
                .andExpect(view().name("register"))
                .andExpect(model().attribute("error", "Passwords do not match"))
                .andExpect(model().attribute("username", "bob"))
                .andExpect(content().string(containsString("Passwords do not match")))
                .andExpect(content().string(containsString("value=\"bob\"")));
    }

    @Test
    void registerWithoutCsrfIsForbidden() throws Exception {
        mvc.perform(post("/register")
                .param("username", "bob")
                .param("password", "secret1")
                .param("confirm", "secret1"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(users);
    }

    @Test
    void registerMissingParameterIsBadRequest() throws Exception {
        mvc.perform(post("/register").with(csrf()).param("username", "bob"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(users);
    }

    @Test
    void loggedInUserCanStillSeeLoginPage() throws Exception {
        mvc.perform(get("/login").with(user(new AppUser(1L, "alice", "x"))))
                .andExpect(status().isOk());
    }
}
