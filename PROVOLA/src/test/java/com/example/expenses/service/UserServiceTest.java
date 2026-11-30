package com.example.expenses.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.example.expenses.model.AppUser;
import com.example.expenses.repo.UserRepository;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    UserRepository users;
    @Mock
    PasswordEncoder encoder;
    @Mock
    CategoryService categories;

    UserService service;

    @BeforeEach
    void setUp() {
        service = new UserService(users, encoder, categories);
    }

    // ---------- register: success ----------

    @Test
    void register_createsUserWithEncodedPasswordAndSeedsDefaultCategories() {
        when(users.findByUsername("alice")).thenReturn(Optional.empty());
        when(encoder.encode("secret1")).thenReturn("HASH");
        when(users.insert("alice", "HASH")).thenReturn(7L);

        long id = service.register("alice", "secret1", "secret1");

        assertThat(id).isEqualTo(7L);
        verify(users).insert("alice", "HASH");
        verify(categories).seedDefaults(7L);
    }

    @Test
    void register_storesEncodedPasswordNeverThePlainOne() {
        when(users.findByUsername("alice")).thenReturn(Optional.empty());
        when(encoder.encode("secret1")).thenReturn("HASH");
        when(users.insert("alice", "HASH")).thenReturn(1L);

        service.register("alice", "secret1", "secret1");

        verify(users, never()).insert("alice", "secret1");
    }

    @Test
    void register_seedsCategoriesOnlyAfterTheUserWasInserted() {
        when(users.findByUsername("alice")).thenReturn(Optional.empty());
        when(encoder.encode("secret1")).thenReturn("HASH");
        when(users.insert("alice", "HASH")).thenReturn(3L);

        service.register("alice", "secret1", "secret1");

        InOrder order = inOrder(users, categories);
        order.verify(users).insert("alice", "HASH");
        order.verify(categories).seedDefaults(3L);
    }

    @Test
    void register_trimsAndLowercasesUsername() {
        when(users.findByUsername("alice")).thenReturn(Optional.empty());
        when(encoder.encode("secret1")).thenReturn("HASH");
        when(users.insert("alice", "HASH")).thenReturn(5L);

        service.register("  AlIcE  ", "secret1", "secret1");

        verify(users).findByUsername("alice");
        verify(users).insert("alice", "HASH");
    }

    @Test
    void register_acceptsAllAllowedUsernameCharacters() {
        when(users.findByUsername("a_b.c-9")).thenReturn(Optional.empty());
        when(encoder.encode("secret1")).thenReturn("HASH");
        when(users.insert("a_b.c-9", "HASH")).thenReturn(2L);

        assertThat(service.register("a_b.c-9", "secret1", "secret1")).isEqualTo(2L);
    }

    @Test
    void register_acceptsUsernameOfExactly3And30Characters() {
        String min = "abc";
        String max = "a".repeat(30);
        when(users.findByUsername(min)).thenReturn(Optional.empty());
        when(users.findByUsername(max)).thenReturn(Optional.empty());
        when(encoder.encode("secret1")).thenReturn("HASH");
        when(users.insert(min, "HASH")).thenReturn(1L);
        when(users.insert(max, "HASH")).thenReturn(2L);

        assertThat(service.register(min, "secret1", "secret1")).isEqualTo(1L);
        assertThat(service.register(max, "secret1", "secret1")).isEqualTo(2L);
    }

    @Test
    void register_acceptsPasswordsOfExactly6And72Characters() {
        String p6 = "123456";
        String p72 = "p".repeat(72);
        when(users.findByUsername("bob")).thenReturn(Optional.empty());
        when(encoder.encode(p6)).thenReturn("H6");
        when(encoder.encode(p72)).thenReturn("H72");
        when(users.insert("bob", "H6")).thenReturn(1L);
        when(users.insert("bob", "H72")).thenReturn(2L);

        assertThat(service.register("bob", p6, p6)).isEqualTo(1L);
        assertThat(service.register("bob", p72, p72)).isEqualTo(2L);
    }

    // ---------- register: validation ----------

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", "   ", "ab", "  ab  ", "has space", "bad!name", "ünï", "semi;colon", "a@b.com" })
    void register_rejectsInvalidUsernames(String username) {
        assertThatThrownBy(() -> service.register(username, "secret1", "secret1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Username must be 3-30 characters");
        verifyNoInteractions(users, encoder, categories);
    }

    @Test
    void register_rejectsUsernameLongerThan30Characters() {
        String tooLong = "a".repeat(31);

        assertThatThrownBy(() -> service.register(tooLong, "secret1", "secret1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Username must be 3-30 characters");
        verifyNoInteractions(users, encoder, categories);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "", "1", "12345" })
    void register_rejectsPasswordsShorterThan6(String password) {
        assertThatThrownBy(() -> service.register("alice", password, password))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Password must be 6-72 characters");
        verifyNoInteractions(users, encoder, categories);
    }

    @Test
    void register_rejectsPasswordLongerThan72Characters() {
        String tooLong = "p".repeat(73);

        assertThatThrownBy(() -> service.register("alice", tooLong, tooLong))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Password must be 6-72 characters");
        verifyNoInteractions(users, encoder, categories);
    }

    @Test
    void register_rejectsMismatchingConfirmation() {
        assertThatThrownBy(() -> service.register("alice", "secret1", "secret2"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Passwords do not match");
        verifyNoInteractions(users, encoder, categories);
    }

    @Test
    void register_rejectsMissingConfirmation() {
        assertThatThrownBy(() -> service.register("alice", "secret1", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Passwords do not match");
    }

    @Test
    void register_rejectsDuplicateUsernameFoundByLookup() {
        when(users.findByUsername("alice")).thenReturn(Optional.of(new AppUser(1, "alice", "HASH")));

        assertThatThrownBy(() -> service.register("Alice", "secret1", "secret1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Username is already taken");
        verify(users, never()).insert(anyString(), anyString());
        verifyNoInteractions(encoder, categories);
    }

    @Test
    void register_translatesDataIntegrityViolationIntoUsernameTaken() {
        when(users.findByUsername("alice")).thenReturn(Optional.empty());
        when(encoder.encode("secret1")).thenReturn("HASH");
        when(users.insert("alice", "HASH")).thenThrow(new DataIntegrityViolationException("unique"));

        assertThatThrownBy(() -> service.register("alice", "secret1", "secret1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Username is already taken");
        verifyNoInteractions(categories);
    }

    @Test
    void register_doesNotSeedCategoriesWhenRegistrationFails() {
        assertThatThrownBy(() -> service.register("alice", "secret1", "different"))
                .isInstanceOf(IllegalArgumentException.class);

        verify(categories, never()).seedDefaults(anyLong());
    }

    // ---------- loadUserByUsername ----------

    @Test
    void loadUserByUsername_returnsUserWhenFound() {
        AppUser bob = new AppUser(4, "bob", "HASH");
        when(users.findByUsername("bob")).thenReturn(Optional.of(bob));

        UserDetails details = service.loadUserByUsername("bob");

        assertThat(details).isSameAs(bob);
        assertThat(details.getUsername()).isEqualTo("bob");
    }

    @Test
    void loadUserByUsername_trimsAndLowercasesBeforeLookup() {
        AppUser bob = new AppUser(4, "bob", "HASH");
        when(users.findByUsername("bob")).thenReturn(Optional.of(bob));

        assertThat(service.loadUserByUsername("  BoB ")).isSameAs(bob);
        verify(users).findByUsername("bob");
    }

    @Test
    void loadUserByUsername_throwsWhenUserIsUnknown() {
        when(users.findByUsername("ghost")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.loadUserByUsername("ghost"))
                .isInstanceOf(UsernameNotFoundException.class)
                .hasMessage("User not found");
    }

    @Test
    void loadUserByUsername_nullUsernameIsLookedUpAsEmptyStringAndNotFound() {
        when(users.findByUsername("")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.loadUserByUsername(null))
                .isInstanceOf(UsernameNotFoundException.class);
        verify(users).findByUsername("");
    }
}
