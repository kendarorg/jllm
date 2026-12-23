package org.kendar.llm.harness.util;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EnvWhitelistTest {

    @Test
    void defaultIsPathHomeLangTermJavaHome() {
        assertEquals(List.of("PATH", "HOME", "LANG", "TERM", "JAVA_HOME"), EnvWhitelist.DEFAULT);
        assertTrue(EnvWhitelist.defaults().containsAll(EnvWhitelist.DEFAULT));
        assertEquals(EnvWhitelist.defaults(), EnvWhitelist.orDefault(null));
        assertEquals(List.of(), EnvWhitelist.orDefault(List.of()));
    }

    @Test
    void secretsAreRecognizedInAnyCase() {
        for (String n : List.of("JLLM_HOME", "jllm_token", "OPENAI_API_KEY", "my_apikey", "AWS_SECRET_ACCESS_KEY",
                "DB_PASSWORD", "db_Password", "SSH_KEY", "Monkey", "GITHUB_TOKEN", "github_token", "AWS_CREDENTIALS", "DB_PASSWD", "AUTHORIZATION",
                "HTTP_AUTH", "GOOGLE_APPLICATION_CREDENTIAL")) {
            assertTrue(EnvWhitelist.isSecret(n), n);
        }
        for (String n : List.of("PATH", "HOME", "LANG", "TERM", "JAVA_HOME", "USER")) {
            assertFalse(EnvWhitelist.isSecret(n), n);
        }
    }

    @Test
    void secretsAreStrippedEvenWhenWhitelisted() {
        Map<String, String> env = new LinkedHashMap<>();
        for (String n : List.of("PATH", "HOME", "JLLM_ADMIN_PASSWORD", "OPENAI_API_KEY", "X_SECRET", "db_password", "OTHER")) {
            env.put(n, "v");
        }

        EnvWhitelist.apply(env, List.of("*"));

        assertEquals(List.of("PATH", "HOME", "OTHER"), List.copyOf(env.keySet()));

        Map<String, String> named = new LinkedHashMap<>(Map.of("PATH", "p", "JLLM_X", "1", "MY_API_KEY", "k"));
        EnvWhitelist.apply(named, List.of("PATH", "JLLM_X", "MY_API_KEY"));
        assertEquals(Map.of("PATH", "p"), named);
    }

    @Test
    void nothingPassesWithAnEmptyList() {
        Map<String, String> env = new LinkedHashMap<>(Map.of("PATH", "p"));
        EnvWhitelist.apply(env, List.of());
        assertTrue(env.isEmpty());
    }

    @Test
    void credentialUrlsAreSecretsWhateverTheName() {
        assertTrue(EnvWhitelist.isSecret("DATABASE_URL", "postgres://app:s3cret@db:5432/x"));
        assertTrue(EnvWhitelist.isSecret("HTTP_PROXY", "http://user:pw@proxy:3128"));
        assertTrue(EnvWhitelist.isSecret("REPO", "git clone https://u:t0ken@host/r.git"));
        assertFalse(EnvWhitelist.isSecret("REPO", "ssh://git@github.com/r.git"));
        assertFalse(EnvWhitelist.isSecret("HOMEPAGE", "https://example.com/a@b"));
        assertFalse(EnvWhitelist.isSecret("PATH", "/usr/bin:/bin"));
        assertFalse(EnvWhitelist.isSecret("X", null));

        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/bin");
        env.put("DATABASE_URL", "postgres://app:s3cret@db/x");
        env.put("LANG", "C");
        EnvWhitelist.apply(env, List.of("*"));
        assertEquals(List.of("PATH", "LANG"), List.copyOf(env.keySet()));
    }

    @Test
    void gitIdentityIsStrippedByDefaultAndPassesWhenListed() {
        var env = new java.util.HashMap<>(java.util.Map.of("GIT_AUTHOR_NAME", "n", "GIT_COMMITTER_EMAIL", "e", "PATH", "p"));
        EnvWhitelist.apply(env, EnvWhitelist.DEFAULT);
        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of("PATH"), env.keySet());

        var listed = new java.util.HashMap<>(java.util.Map.of("GIT_AUTHOR_NAME", "n", "GIT_COMMITTER_EMAIL", "e", "PATH", "p"));
        EnvWhitelist.apply(listed, java.util.List.of("PATH", "GIT_AUTHOR_*", "GIT_COMMITTER_*"));
        org.junit.jupiter.api.Assertions.assertEquals(3, listed.size());
    }
}
