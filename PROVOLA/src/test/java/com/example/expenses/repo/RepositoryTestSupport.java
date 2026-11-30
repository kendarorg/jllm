package com.example.expenses.repo;

import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

/**
 * Base class for repository tests: a fresh SQLite file per test (in a JUnit temp dir),
 * foreign keys ON, schema.sql applied, no Spring context.
 */
abstract class RepositoryTestSupport {

    @TempDir
    Path tempDir;

    JdbcTemplate jdbc;

    @BeforeEach
    void createDatabase() {
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        SQLiteDataSource ds = new SQLiteDataSource(config);
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());

        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        DatabasePopulatorUtils.execute(populator, ds);

        jdbc = new JdbcTemplate(ds);
    }

    /** Inserts a user (via UserRepository) and returns its id. */
    long newUser(String username) {
        return new UserRepository(jdbc).insert(username, "hash-" + username);
    }
}
