package com.example.expenses.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

import com.example.expenses.model.AppUser;

class UserRepositoryTest extends RepositoryTestSupport {

    private UserRepository repo;

    @BeforeEach
    void setUp() {
        repo = new UserRepository(jdbc);
    }

    @Test
    void insertReturnsGeneratedId() {
        long id = repo.insert("alice", "hash1");
        assertTrue(id > 0);
    }

    @Test
    void insertReturnsDistinctIds() {
        long a = repo.insert("alice", "h1");
        long b = repo.insert("bob", "h2");
        assertNotEquals(a, b);
    }

    @Test
    void findByUsernameFound() {
        long id = repo.insert("alice", "hash1");

        Optional<AppUser> found = repo.findByUsername("alice");

        assertTrue(found.isPresent());
        assertEquals(id, found.get().getId());
        assertEquals("alice", found.get().getUsername());
        assertEquals("hash1", found.get().getPassword());
    }

    @Test
    void findByUsernameNotFound() {
        repo.insert("alice", "hash1");
        assertTrue(repo.findByUsername("nobody").isEmpty());
    }

    @Test
    void findByUsernameIsExactMatch() {
        repo.insert("alice", "hash1");
        assertTrue(repo.findByUsername("ALICE").isEmpty());
        assertTrue(repo.findByUsername("alic").isEmpty());
    }

    @Test
    void duplicateUsernameIsRejected() {
        repo.insert("alice", "hash1");
        assertThrows(DataAccessException.class, () -> repo.insert("alice", "hash2"));
        // original row is untouched
        assertEquals("hash1", repo.findByUsername("alice").get().getPassword());
    }

    @Test
    void nullPasswordIsRejected() {
        assertThrows(DataAccessException.class, () -> repo.insert("alice", null));
    }
}
