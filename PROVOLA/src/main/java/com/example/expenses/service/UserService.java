package com.example.expenses.service;

import java.util.regex.Pattern;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.expenses.repo.UserRepository;

@Service
public class UserService implements UserDetailsService {

    private static final Pattern USERNAME = Pattern.compile("[a-z0-9_.-]{3,30}");

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final CategoryService categories;

    public UserService(UserRepository users, PasswordEncoder encoder, CategoryService categories) {
        this.users = users;
        this.encoder = encoder;
        this.categories = categories;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        return users.findByUsername(username == null ? "" : username.trim().toLowerCase())
                .orElseThrow(() -> new UsernameNotFoundException("User not found"));
    }

    /** Creates the user and a starter category tree. Throws IllegalArgumentException with a user-facing message. */
    @Transactional
    public long register(String username, String password, String confirm) {
        String name = username == null ? "" : username.trim().toLowerCase();
        if (!USERNAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Username must be 3-30 characters: letters, digits, '_', '.', '-'");
        }
        if (password == null || password.length() < 6 || password.length() > 72) {
            throw new IllegalArgumentException("Password must be 6-72 characters");
        }
        if (!password.equals(confirm)) {
            throw new IllegalArgumentException("Passwords do not match");
        }
        if (users.findByUsername(name).isPresent()) {
            throw new IllegalArgumentException("Username is already taken");
        }
        long id;
        try {
            id = users.insert(name, encoder.encode(password));
        } catch (DataIntegrityViolationException e) {
            throw new IllegalArgumentException("Username is already taken");
        }
        categories.seedDefaults(id);
        return id;
    }
}
