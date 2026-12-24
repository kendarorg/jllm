package org.kendar.llm.web;

import java.io.IOException;
import org.kendar.llm.web.commons.JllmProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The starter's classes ({@code org.kendar.llm.web.spring}) are registered by its auto-configuration, which knows
 * which of them apply: they are not component-scanned.
 */
@SpringBootApplication
@ComponentScan(excludeFilters = {
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class),
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = AutoConfigurationExcludeFilter.class),
        @ComponentScan.Filter(type = FilterType.REGEX, pattern = "org[.]kendar[.]llm[.]web[.]spring[.].*")})
public class JllmWebApplication {
    static final String ASK_TOKEN = "ASK_TOKEN";
    static final int TOKEN_WAIT_SECONDS = 30;
    private static final Set<String> KEYLESS_PROVIDERS = Set.of("llamacpp", "ollama", "fake");

    /** The flags the CLI takes too, spelled the same (CLI-only: --mode, --prompt, --sandbox-clean, --sandbox-clean-all). */
    static final String USAGE = "Usage: jllm-web [--provider anthropic|openai|openaiGpt62|gemini|grok|qwen|llamacpp|ollama|fake] [--model M] "
            + "[--base-url U] [--api-key K] [--chats-dir DIR] [--system-prompt TEXT] [--max-turns N] "
            + "[--context-tokens TOKENS] [--search-api-key BRAVE_KEY] [--import-config DIR] "
            + "[--context-strategy compaction|mnemonic|scope] [--max-tokens TOKENS] [--small-model] "
            + "[--docker-scope chat|user] "
            + "[--docker-remote] [--docker-remote-host ADDRESS]"
            + System.lineSeparator() + "Subcommands (jllm-web backup|restore|maintenance --help): " + "backup FILE, restore FILE, maintenance on|off"
            + System.lineSeparator() + "Flags take --flag value or --flag=value. Spring's own flags (--server.port=9000) work too.";

    public static void main(String[] args) {
        org.kendar.llm.commons.ForceQuit.install(); // open chats can hold the ordered stop: a second Ctrl+C kills
        if (BackupCli.is(args)) {
            System.exit(backupCommand(args));
        }
        args = normalize(args);
        for (String a : args) {
            if (a.equals("-h") || a.equals("--help")) {
                System.out.println(USAGE);
                return;
            }
        }
        String importDir = importConfig(args);
        if (importDir != null) {
            // one-time import: no key to ask for, no public port; the process ends when the import is done
            args = withImport(args, importDir);
            System.exit(SpringApplication.exit(SpringApplication.run(JllmWebApplication.class, args)));
        }
        waitForApiKey(args);
        SpringApplication.run(JllmWebApplication.class, args);
    }

    /**
     * {@code backup}, {@code restore} and {@code maintenance} (see {@link BackupCli}): starts the stores like the
     * server, without the public port and the backup schedule, runs the command and returns the exit code.
     */
    private static int backupCommand(String[] args) {
        for (String a : args) {
            if (a.equals("-h") || a.equals("--help")) {
                System.out.println(BackupCli.USAGE);
                return 0;
            }
        }
        BackupCli.Command cmd;
        try {
            cmd = BackupCli.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println(BackupCli.USAGE);
            return 2;
        }
        java.util.List<String> spring = new java.util.ArrayList<>(java.util.List.of(normalize(cmd.rest().toArray(String[]::new))));
        spring.addAll(java.util.List.of("--server.port=0", "--server.address=127.0.0.1", "--jllm.backup.schedule=",
                "--spring.main.banner-mode=off"));
        try (var ctx = SpringApplication.run(JllmWebApplication.class, spring.toArray(String[]::new))) {
            return BackupCli.run(cmd, ctx.getBean(org.kendar.llm.web.backup.BackupService.class), System::getenv, System.in,
                    System.out, System.err);
        }
    }

    /** The folder of {@code --import-config DIR} or {@code --import-config=DIR}; null when absent. */
    static String importConfig(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--import-config=")) return args[i].substring("--import-config=".length());
            if (args[i].equals("--import-config")) {
                if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                    throw new IllegalArgumentException("--import-config needs the folder to import");
                }
                return args[i + 1];
            }
        }
        return null;
    }

    /** The arguments without the import flag, plus the properties that make the run an import on a private port. */
    static String[] withImport(String[] args, String dir) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--import-config=")) continue;
            if (args[i].equals("--import-config")) {
                i++;
                continue;
            }
            out.add(args[i]);
        }
        out.add("--jllm.import-config=" + dir);
        out.add("--server.port=0");
        out.add("--server.address=127.0.0.1");
        return out.toArray(String[]::new);
    }

    /**
     * Before Spring starts: if no API key is available (command line, system property, env), waits up to
     * {@value #TOKEN_WAIT_SECONDS}s for it to be typed on stdin, then publishes it as {@code jllm.api-key}.
     */
    private static void waitForApiKey(String[] args) {
        String provider = arg(args, "jllm.provider");
        if (provider == null) provider = System.getProperty("jllm.provider");
        if (provider == null) provider = System.getenv("JLLM_PROVIDER");
        if (provider == null || provider.isBlank()) return; // none: the stored default provider (admin) applies
        provider = provider.toLowerCase(Locale.ROOT);
        if (KEYLESS_PROVIDERS.contains(provider)) return;

        String key = arg(args, "jllm.api-key");
        if (key == null) key = System.getProperty("jllm.api-key");
        if (key == null) key = System.getenv("JLLM_API_KEY");
        if (key == null) key = System.getenv(provider.toUpperCase(Locale.ROOT) + "_API_KEY");
        if (key != null && !key.isBlank() && !ASK_TOKEN.equals(key)) return;

        System.out.println("No API key for provider '" + provider + "'. Enter it within "
                + TOKEN_WAIT_SECONDS + "s (or set " + provider.toUpperCase(Locale.ROOT) + "_API_KEY):");
        CompletableFuture<String> input = CompletableFuture.supplyAsync(() -> {
            try {
                return new BufferedReader(new InputStreamReader(System.in)).readLine();
            } catch (IOException e) {
                return null;
            }
        });
        try {
            String typed = input.get(TOKEN_WAIT_SECONDS, TimeUnit.SECONDS);
            if (typed != null && !typed.isBlank()) {
                System.setProperty("jllm.api-key", typed.trim());
                return;
            }
        } catch (InterruptedException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            // timeout or interrupted
        }
        System.out.println("No API key provided; starting without it.");
    }

    /**
     * Accepts the same short flags as the CLI: {@code --sandbox docker}, {@code --sandbox=docker}, {@code --small-model}
     * become {@code --jllm.sandbox=docker}, {@code --jllm.small-model=true}. Anything else, including the long
     * Spring's own flags are left alone.
     */
    static String[] normalize(String[] args) {
        Set<String> known = new java.util.HashSet<>();
        for (var c : JllmProperties.class.getRecordComponents()) {
            known.add(c.getName().replaceAll("([A-Z])", "-$1").toLowerCase(Locale.ROOT));
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                out.add(a);
                continue;
            }
            int eq = a.indexOf('=');
            String key = a.substring(2, eq < 0 ? a.length() : eq);
            if (!known.contains(key)) {
                out.add(a);
            } else if (eq >= 0) {
                out.add("--jllm." + key + a.substring(eq));
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                out.add("--jllm." + key + "=" + args[++i]);
            } else {
                out.add("--jllm." + key + "=true"); // flag without a value, e.g. --small-model
            }
        }
        return out.toArray(String[]::new);
    }

    private static String arg(String[] args, String name) {
        String prefix = "--" + name + "=";
        for (String a : args) if (a.startsWith(prefix)) return a.substring(prefix.length());
        return null;
    }
}
