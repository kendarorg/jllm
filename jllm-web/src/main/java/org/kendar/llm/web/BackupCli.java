package org.kendar.llm.web;

import org.kendar.llm.web.backup.BackupRequest;
import org.kendar.llm.web.backup.BackupService;
import org.kendar.llm.web.backup.RestoreRequest;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * The web jar subcommands {@code backup}, {@code restore} and {@code maintenance}: thin wrappers over the
 * {@link BackupService} the admin API uses. The command runs against the stores the properties name, so stop the
 * server first for a file or SQLite store (a SQL server store can be shared with a running node: use maintenance).
 * Exit code 0 on success, 1 on failure, 2 on a usage error. The passphrase never comes from an argument: an environment
 * variable ({@code --passphrase-env NAME}) or the first line of stdin ({@code --passphrase-stdin}).
 */
final class BackupCli {

    static final String ACTOR = "cli";
    static final String USAGE = String.join(System.lineSeparator(),
            "jllm-web backup FILE [--include-chats] [--include-files] [--include-secrets] [--encrypt-archive] [PASSPHRASE]",
            "jllm-web restore FILE [--mode replace|merge] [--skip SECTION[,SECTION]] [--leave-maintenance] [--validate-only] [PASSPHRASE]",
            "jllm-web maintenance on|off [--message TEXT]",
            "PASSPHRASE: --passphrase-env NAME (environment variable) or --passphrase-stdin (first line of stdin); 8+ characters to write.",
            "Other flags (--jllm.store=sql, --jllm.sql.url=..., --jllm.webauth-dir=...) select the store, as for the server.");

    /** A parsed subcommand. */
    record Command(String name, Path file, boolean chats, boolean files, boolean secrets, boolean encrypt, String mode,
                   Set<String> skip, boolean leaveMaintenance, boolean validateOnly, boolean maintenanceOn, String message,
                   String passphraseEnv, boolean passphraseStdin, List<String> rest) {
    }

    private BackupCli() {
    }

    static boolean is(String[] args) {
        return args.length > 0 && Set.of("backup", "restore", "maintenance").contains(args[0]);
    }

    /** @throws IllegalArgumentException on a usage error (the message says what) */
    static Command parse(String[] args) {
        String name = args[0];
        Path file = null;
        boolean chats = false, files = false, secrets = false, encrypt = false, leave = false, validateOnly = false, on = false;
        boolean stdin = false;
        String mode = "replace", message = null, env = null, state = null;
        Set<String> skip = new LinkedHashSet<>();
        List<String> rest = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--include-chats" -> chats = true;
                case "--include-files" -> files = true;
                case "--include-secrets" -> secrets = true;
                case "--encrypt-archive" -> encrypt = true;
                case "--leave-maintenance" -> leave = true;
                case "--validate-only" -> validateOnly = true;
                case "--passphrase-stdin" -> stdin = true;
                case "--passphrase-env" -> env = value(args, ++i, a);
                case "--mode" -> mode = value(args, ++i, a);
                case "--message" -> message = value(args, ++i, a);
                case "--skip" -> {
                    for (String s : value(args, ++i, a).split(",")) if (!s.isBlank()) skip.add(s.strip());
                }
                case "--passphrase" -> throw new IllegalArgumentException(
                        "The passphrase is never taken from the command line: use --passphrase-env NAME or --passphrase-stdin");
                default -> {
                    if (a.startsWith("--passphrase=")) {
                        throw new IllegalArgumentException(
                                "The passphrase is never taken from the command line: use --passphrase-env NAME or --passphrase-stdin");
                    }
                    if (a.startsWith("--")) rest.add(a); // a Spring or jllm property of the store
                    else if (name.equals("maintenance") && state == null) state = a;
                    else if (!name.equals("maintenance") && file == null) file = Path.of(a);
                    else throw new IllegalArgumentException("Unexpected argument " + a);
                }
            }
        }
        if (env != null && stdin) throw new IllegalArgumentException("Give --passphrase-env or --passphrase-stdin, not both");
        if (name.equals("maintenance")) {
            if (state == null || !(state.equals("on") || state.equals("off"))) throw new IllegalArgumentException("maintenance needs on or off");
            on = state.equals("on");
        } else if (file == null) {
            throw new IllegalArgumentException(name + " needs the archive file");
        }
        if (!mode.equals("replace") && !mode.equals("merge")) throw new IllegalArgumentException("--mode is replace or merge");
        return new Command(name, file, chats, files, secrets, encrypt, mode, skip, leave, validateOnly, on, message, env, stdin, rest);
    }

    private static String value(String[] args, int i, String flag) {
        if (i >= args.length) throw new IllegalArgumentException(flag + " needs a value");
        return args[i];
    }

    /** The passphrase of the command; null when none was asked for. */
    static char[] passphrase(Command c, Function<String, String> env, InputStream stdin) throws IOException {
        if (c.passphraseEnv() != null) {
            String v = env.apply(c.passphraseEnv());
            if (v == null || v.isEmpty()) throw new IllegalArgumentException("The environment variable " + c.passphraseEnv() + " is not set");
            return v.toCharArray();
        }
        if (c.passphraseStdin()) {
            String line = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8)).readLine();
            if (line == null || line.isEmpty()) throw new IllegalArgumentException("No passphrase on stdin");
            return line.toCharArray();
        }
        return null;
    }

    /** Runs the command; returns the exit code. */
    static int run(Command c, BackupService service, Function<String, String> env, InputStream stdin, PrintStream out, PrintStream err) {
        try {
            char[] pass = passphrase(c, env, stdin);
            return switch (c.name()) {
                case "backup" -> backup(c, service, pass, out);
                case "restore" -> restore(c, service, pass, out, err);
                default -> maintenance(c, service, out);
            };
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 2;
        } catch (IOException | RuntimeException e) { // boundary: the exit code reports it
            err.println(c.name() + " failed: " + e.getMessage());
            return 1;
        }
    }

    private static int backup(Command c, BackupService service, char[] pass, PrintStream out) throws IOException {
        if ((c.secrets() || c.encrypt()) && (pass == null || pass.length < 8)) {
            throw new IllegalArgumentException("--include-secrets and --encrypt-archive need a passphrase of 8 or more characters");
        }
        Path target = c.file().toAbsolutePath().normalize();
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".part");
        try {
            BackupService.Summary s;
            try (OutputStream o = Files.newOutputStream(tmp)) {
                s = service.backup(o, new BackupRequest(c.secrets(), pass, c.encrypt(), c.chats(), c.files(), null), ACTOR);
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            out.println("backup written to " + target + ": " + s.sections() + " " + s.counts());
            return 0;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static int restore(Command c, BackupService service, char[] pass, PrintStream out, PrintStream err) throws IOException {
        Path file = c.file().toAbsolutePath().normalize();
        if (!Files.isRegularFile(file)) throw new IOException("No such file: " + file);
        RestoreRequest req = new RestoreRequest(c.mode(), c.leaveMaintenance(), pass, c.skip());
        var report = service.validate(file, req, ACTOR);
        report.warnings().forEach(w -> out.println("warning: " + w));
        if (!report.ok()) {
            report.errors().forEach(e -> err.println("error: " + e));
            err.println("restore refused: the archive cannot be restored");
            return 1;
        }
        out.println("validated " + file + " (sha256 " + report.sha256() + ")");
        if (c.validateOnly()) return 0;
        var task = service.startRestore(file, req, ACTOR);
        while ("RUNNING".equals(task.state())) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while the restore was running; check the instance (it may be in maintenance)");
            }
        }
        if ("DONE".equals(task.state())) {
            out.println(task.message());
            return 0;
        }
        err.println("restore " + task.state() + ": " + task.message());
        return 1;
    }

    private static int maintenance(Command c, BackupService service, PrintStream out) {
        if (c.maintenanceOn()) {
            service.enterMaintenance(ACTOR, c.message());
            out.println("maintenance on");
        } else {
            service.leaveMaintenance(ACTOR);
            out.println("maintenance off");
        }
        return 0;
    }
}
