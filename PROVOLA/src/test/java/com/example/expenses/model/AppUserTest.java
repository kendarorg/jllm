package com.example.expenses.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

class AppUserTest {

    private final AppUser user = new AppUser(42L, "alice", "hash");

    @Test
    void gettersReturnConstructorValues() {
        assertEquals(42L, user.getId());
        assertEquals("alice", user.getUsername());
        assertEquals("hash", user.getPassword());
    }

    @Test
    void hasSingleRoleUserAuthority() {
        Collection<? extends GrantedAuthority> authorities = user.getAuthorities();
        assertEquals(1, authorities.size());
        assertTrue(authorities.stream().map(GrantedAuthority::getAuthority)
                .collect(Collectors.toList()).contains("ROLE_USER"));
    }

    @Test
    void accountFlagsAreAllTrue() {
        assertTrue(user.isAccountNonExpired());
        assertTrue(user.isAccountNonLocked());
        assertTrue(user.isCredentialsNonExpired());
        assertTrue(user.isEnabled());
    }

    @Test
    void isUserDetails() {
        UserDetails details = user;
        assertEquals("alice", details.getUsername());
    }
}
