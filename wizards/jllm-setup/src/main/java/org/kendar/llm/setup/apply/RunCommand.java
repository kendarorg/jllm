package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.SetupFile;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.setup.group.PluginFolder;
import org.kendar.llm.setup.group.Secrets;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Group 8: the command that starts the jllm the wizard configured. Built from the wizard choices: the interface,
 * the target, the auth mode, the plugin folder and the jars the user chose; off Linux, a role on the shared-local
 * sandbox adds the switch the web needs to start without bwrap. Secrets never appear: the OIDC client secret
 * and the SQL credentials are environment variables, and provider keys are never written by the wizard.
 */
public final class RunCommand {

    static final String OIDC_SECRET_ENV = "JLLM_OIDC_CLIENT_SECRET";
    static final String WEB_JAR_PLACEHOLDER = "jllm-web.jar";
    static final String CLI_JAR_PLACEHOLDER = "jllm-cli.jar";
    static final String LIB_EXT = "lib-ext";
    static final String SQL_JARS = "sql";
    static final String GRAAL_DIR_PROPERTY = "jllm.graal.dir";
    static final String CLI_MAIN = "org.kendar.llm.cli.Main";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_@%+=:,./-]+");
    private static final Pattern SAFE_WINDOWS = Pattern.compile("[A-Za-z0-9_@%+=:,./\\\\-]+");
    /** Bare words PowerShell passes unchanged: no {@code @} (splatting), no {@code ,} (array), no {@code %}. */
    private static final Pattern SAFE_POWERSHELL = Pattern.compile("[A-Za-z0-9_+=:./\\\\-]+");
    /** After the name, a found jar is {@code .jar} or {@code -<version>.jar}: nothing a shell could read as code. */
    private static final Pattern FOUND_JAR_SUFFIX = Pattern.compile("(-[A-Za-z0-9._+-]+)?\\.jar");
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().startsWith("windows");
    private static final boolean LINUX = System.getProperty("os.name", "").toLowerCase().startsWith("linux");
    static final String ALLOW_MISSING_BWRAP = "--jllm.web.allow-missing-bwrap=true";
    /** Stands for the settings file beside the bundle's script; needs no quoting, so the scripts hold it as is. */
    static final String BUNDLE_SETTINGS = "@BUNDLE_SETTINGS@";

    /** What to do about the token key when a plugin keeps a token for each user. */
    static final String TOKEN_KEY_NOTE = "set the environment variable JLLM_TOKEN_KEY (openssl rand -base64 32) before "
            + "starting jllm-web and keep the key. Without it the start is refused, or a SQL store holds the tokens in clear.";

    private RunCommand() {
    }

    /**
     * Optional run choices from group 8.
     *
     * @param port         web server port; null keeps the jllm default
     * @param smallModel   CLI: pass {@code --small-model}
     * @param trustProject CLI: pass {@code --trust-project}
     * @param webJar       the jllm-web jar; null keeps the saved one, blank clears it
     * @param cliJar       the jllm-cli jar; null keeps the saved one, blank clears it
     */
    public record Options(Integer port, boolean smallModel, boolean trustProject, String webJar, String cliJar) {
    }

    /** The command with the run options saved in setup.json. */
    public static ObjectNode compose(DraftService drafts) {
        SetupFile.Run run = drafts.run();
        Target.of(drafts.choices().orElse(null));
        return build(drafts, new Options(run.port(), run.smallModel(), run.trustProject(), null, null));
    }

    /** The command with these options, which are saved in setup.json as the last ones. */
    public static ObjectNode compose(DraftService drafts, Options options) {
        if (options.port() != null && (options.port() < 1 || options.port() > 65535)) {
            throw SetupException.badRequest("The port must be between 1 and 65535");
        }
        Target.of(drafts.choices().orElse(null));
        drafts.saveRun(new SetupFile.Run(options.port(), options.smallModel(), options.trustProject()));
        return build(drafts, options);
    }

    private static ObjectNode build(DraftService drafts, Options options) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        if (options.webJar() != null || options.cliJar() != null) {
            drafts.saveJars(options.webJar() != null ? blankToNull(options.webJar()) : choices.webJar(),
                    options.cliJar() != null ? blankToNull(options.cliJar()) : choices.cliJar());
            choices = drafts.choices().orElseThrow();
        }
        ArrayNode commands = MAPPER.createArrayNode();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("applied", drafts.meta().map(meta -> meta.applied()).orElse(false));
        Path setupDir = drafts.setupFile().getParent();
        String webJar = jar(choices.webJar(), drafts.workdir(), setupDir, "jllm-web");
        String cliJar = jar(choices.cliJar(), drafts.workdir(), setupDir, "jllm-cli");
        out.put("webJar", target.web() ? webJar : null);
        out.put("cliJar", target.web() ? null : cliJar);
        ObjectNode saved = out.putObject("options");
        if (options.port() != null) {
            saved.put("port", options.port());
        } else {
            saved.putNull("port");
        }
        saved.put("smallModel", options.smallModel());
        saved.put("trustProject", options.trustProject());
        out.put("setupFile", drafts.setupFile().toString());
        out.set("commands", commands);
        commands.add(target.web() ? web(drafts, choices, target, options, webJar)
                : cli(drafts, choices, options, cliJar, target.root().resolve(target.settingsName()).toString()));
        return out;
    }

    /**
     * The command of the download bundle ({@link Export}), with the saved run options: the command line reads the
     * {@code settings.json} beside the script; the web reads the SQL store the bundle's script fills, its URL from
     * {@code JLLM_SQL_URL}.
     */
    static ObjectNode bundleEntry(DraftService drafts) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        SetupFile.Run run = drafts.run();
        Options options = new Options(run.port(), run.smallModel(), run.trustProject(), null, null);
        Path setupDir = drafts.setupFile().getParent();
        if (target.web()) {
            WizardChoices sql = choices.withStore(new WizardChoices.Store("sql", null, null));
            return web(drafts, sql, new Target(true, null, true), options,
                    jar(choices.webJar(), drafts.workdir(), setupDir, "jllm-web"));
        }
        ObjectNode entry = cli(drafts, choices, options, jar(choices.cliJar(), drafts.workdir(), setupDir, "jllm-cli"),
                BUNDLE_SETTINGS);
        ObjectNode scripts = (ObjectNode) entry.get("scripts");
        scripts.put("sh", scripts.get("sh").asText().replace(BUNDLE_SETTINGS, "\"$(dirname \"$0\")/settings.json\""));
        scripts.put("ps1", scripts.get("ps1").asText().replace(BUNDLE_SETTINGS, "(Join-Path $PSScriptRoot settings.json)"));
        return entry;
    }

    /** Whether a role of the draft uses the shared-local sandbox, which the web refuses to start without bwrap. */
    static boolean sharedLocalRole(DraftService drafts) {
        return drafts.roles().all().stream()
                .map(role -> role.settings().get(Role.SANDBOX))
                .anyMatch(sandbox -> sandbox != null && "shared-local".equals(sandbox.path("kind").asText()));
    }

    /**
     * The chosen jar, else one found under the folder the setup runs in ({@code <name>/target} or the folder itself),
     * else next to setup.json (the release folder, where the setup jar sits beside the jllm jars). A found jar is not
     * saved: a newer build is picked up at the next run.
     */
    static String jar(String chosen, Path workdir, Path setupDir, String name) {
        if (chosen != null) {
            return chosen;
        }
        return found(workdir.resolve(name).resolve("target"), name)
                .or(() -> found(workdir, name))
                .or(() -> found(setupDir, name))
                .map(Path::toString)
                .orElse(null);
    }

    private static Optional<Path> found(Path dir, String name) {
        if (!Files.isDirectory(dir)) {
            return Optional.empty();
        }
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(p -> {
                        String file = p.getFileName().toString();
                        return file.startsWith(name) && FOUND_JAR_SUFFIX.matcher(file.substring(name.length())).matches()
                                && !file.endsWith("-sources.jar") && !file.endsWith("-javadoc.jar");
                    })
                    .filter(Files::isRegularFile)
                    .max(Comparator.comparing(p -> p.getFileName().toString()))
                    .map(p -> p.toAbsolutePath().normalize());
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** The variables the plugin settings name as {@code env:NAME}. */
    private static void pluginVariables(DraftService drafts, List<String> notes) {
        Set<String> names = Secrets.envNames(drafts.sections().get("plugins"));
        if (!names.isEmpty()) {
            notes.add("Set the environment variables the plugin settings name before starting: "
                    + String.join(", ", names) + ".");
        }
    }

    private static ObjectNode web(DraftService drafts, WizardChoices choices, Target target, Options options,
                                  String webJar) {
        List<String> args = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        args.add("java");
        Path libExt = libExt(webJar, notes);
        if (libExt != null) {
            // GraalJS from lib-ext; the SQL store jars from lib-ext/sql only for a SQL target; never the Redis cluster
            args.add("-Dloader.path=" + libExt + (target.sql() ? "," + libExt.resolve(SQL_JARS) : ""));
            args.add("-D" + GRAAL_DIR_PROPERTY + "=" + libExt);
        }
        if (target.sql() && (libExt == null || !Files.isDirectory(libExt.resolve(SQL_JARS)))) {
            notes.add("The SQL store needs its jars in " + LIB_EXT + "/" + SQL_JARS + " next to the jllm-web jar, as the "
                    + "release zip ships them.");
        }
        args.add("-jar");
        args.add(jarArg(webJar, WEB_JAR_PLACEHOLDER, "jllm-web", notes));
        if (target.sql()) {
            args.add("--jllm.store=sql");
            String url = choices.store().jdbcUrl();
            if (url != null) {
                args.add("--jllm.sql.url=" + url);
            } else {
                notes.add("Set the environment variable JLLM_SQL_URL to the JDBC URL of the database (or add "
                        + "--jllm.sql.url=<JDBC URL>): it is known after apply.");
            }
            args.add("--jllm.sql.seed=false");
            notes.add("Set the environment variables JLLM_SQL_USER and JLLM_SQL_PASSWORD to the SQL credentials "
                    + "before starting; the wizard does not store them.");
        } else {
            args.add("--jllm.store=file");
            args.add("--jllm.webauth-dir=" + target.root());
        }
        if (choices.pluginDir() != null) {
            args.add("--jllm.plugin-dir=" + choices.pluginDir());
        }
        if (options.port() != null) {
            args.add("--server.port=" + options.port());
        }
        String mode = choices.authMode() == null ? "password" : choices.authMode();
        args.add("--jllm.auth.mode=" + mode);
        if (!LINUX && sharedLocalRole(drafts)) {
            args.add(ALLOW_MISSING_BWRAP);
            notes.add("A role uses the shared-local sandbox: there is no bwrap on this system, so its commands run "
                    + "unconfined as the server user on the host network. Trusted users only, never on a shared host.");
        }
        String publicUrl = drafts.publicUrl();
        if (publicUrl != null) {
            args.add("--jllm.web.public-url=" + publicUrl);
        }
        if (!"password".equals(mode) && choices.oidc() != null) {
            WizardChoices.Oidc oidc = choices.oidc();
            args.add("--jllm.auth.oidc.issuer=" + oidc.issuer());
            args.add("--jllm.auth.oidc.client-id=" + oidc.clientId());
            args.add("--jllm.auth.oidc.client-secret=env:" + OIDC_SECRET_ENV);
            notes.add("Set the environment variable " + OIDC_SECRET_ENV + " to the OIDC client secret before starting.");
        }
        List<String> tokens = PluginFolder.of(drafts).needingTokenKey(drafts.sections().get("plugins"));
        if (!tokens.isEmpty()) {
            notes.add("Plugins " + String.join(", ", tokens) + " keep a token for each user: " + TOKEN_KEY_NOTE);
        }
        pluginVariables(drafts, notes);
        notes.add("Set the environment variable of every provider API key named by a ${ENV_VAR} reference before starting.");
        return entry("web", args, notes);
    }

    private static ObjectNode cli(DraftService drafts, WizardChoices choices, Options options, String cliJar,
                                  String settings) {
        List<String> notes = new ArrayList<>();
        List<String> args = new ArrayList<>(List.of("java"));
        Path libExt = libExt(cliJar, notes);
        String jar = jarArg(cliJar, CLI_JAR_PLACEHOLDER, "jllm-cli", notes);
        if (libExt != null) {
            // the CLI jar is not a Spring Boot jar: GraalJS goes on the class path
            args.addAll(List.of("-D" + GRAAL_DIR_PROPERTY + "=" + libExt,
                    "-cp", jar + (WINDOWS ? ";" : ":") + libExt + File.separator + "*", CLI_MAIN));
        } else {
            args.addAll(List.of("-jar", jar));
        }
        args.addAll(List.of("--settings", settings));
        if (choices.pluginDir() != null) {
            args.add("--plugin-dir");
            args.add(choices.pluginDir());
        }
        if (options.smallModel()) {
            args.add("--small-model");
        }
        if (options.trustProject()) {
            args.add("--trust-project");
        }
        pluginVariables(drafts, notes);
        notes.add("Set the environment variable of every provider API key named by a ${ENV_VAR} reference before starting.");
        return entry("cli", args, notes);
    }

    /**
     * The {@code lib-ext} folder next to the jar, as the release zip lays it out: it holds the GraalJS set of
     * {@code run_js} (fetched by setup / fetch-graaljs) and the SQL store jars in {@code sql/}. Null, with a note,
     * when the jar is not chosen or has no such folder: jllm then starts without {@code run_js}.
     */
    static Path libExt(String jar, List<String> notes) {
        if (jar != null) {
            Path parent = Path.of(jar).toAbsolutePath().normalize().getParent();
            if (parent != null && Files.isDirectory(parent.resolve(LIB_EXT))) {
                return parent.resolve(LIB_EXT);
            }
        }
        notes.add("No " + LIB_EXT + " folder next to the jar: run_js (GraalJS) stays off. In the release, run setup or "
                + "fetch-graaljs to fill it.");
        return null;
    }

    private static String jarArg(String jar, String placeholder, String name, List<String> notes) {
        if (jar == null) {
            notes.add("Choose the " + name + " jar above: " + placeholder + " is only a placeholder.");
            return placeholder;
        }
        if (!Files.isRegularFile(Path.of(jar))) {
            notes.add("The " + name + " jar " + jar + " is not on this machine: check the path where jllm runs.");
        }
        return jar;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static ObjectNode entry(String solution, List<String> args, List<String> notes) {
        args.forEach(RunCommand::checkArg);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("solution", solution);
        out.put("command", args.stream().map(arg -> quote(arg, WINDOWS)).reduce((a, b) -> a + " " + b).orElse(""));
        out.set("notes", MAPPER.valueToTree(notes));
        ObjectNode scripts = out.putObject("scripts");
        scripts.put("sh", script(args, notes, "#!/bin/sh\n", "# ", "\n", a -> quote(a, false), "exec ", " \"$@\""));
        scripts.put("bat", script(args, notes, "@echo off\r\n", "REM ", "\r\n",
                a -> quote(a, true).replace("%", "%%"), "", " %*"));
        scripts.put("ps1", script(args, notes, "", "# ", "\n", RunCommand::quotePowerShell, "", " @args"));
        return out;
    }

    private static String script(List<String> args, List<String> notes, String head, String comment, String eol,
                                 java.util.function.Function<String, String> quoter, String prefix, String suffix) {
        StringBuilder out = new StringBuilder(head);
        for (String note : notes) {
            // a note can name a path: a line break in it would end the comment and start a command
            out.append(comment).append(oneLine(note)).append(eol);
        }
        out.append(prefix).append(args.stream().map(quoter).reduce((a, b) -> a + " " + b).orElse(""))
                .append(suffix).append(eol);
        return out.toString();
    }

    static String oneLine(String text) {
        return text.replaceAll("[\\r\\n\\u0085\\u2028\\u2029]+", " ");
    }

    /**
     * Refuses a value that cannot be written into a start command safely: a control character (a line break ends the
     * command and starts another) or a double quote (cmd has no escape for it inside a quoted argument).
     */
    static void checkArg(String arg) {
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (Character.isISOControl(c) || c == '"' || c == '\u2028' || c == '\u2029') {
                throw SetupException.badRequest("This value cannot be written into a start command safely (it holds a "
                        + "double quote or a control character): " + oneLine(arg).replaceAll("\\p{Cntrl}", "?"));
            }
        }
    }

    /**
     * One argument of a PowerShell script: single quotes, every quote doubled (PowerShell also reads the typographic
     * single quotes as quotes). A word that starts with a single {@code -} and holds a dot is quoted too: Windows
     * PowerShell splits {@code -Dloader.path=x} into {@code -Dloader} and {@code .path=x}.
     */
    static String quotePowerShell(String arg) {
        if (BUNDLE_SETTINGS.equals(arg) || (SAFE_POWERSHELL.matcher(arg).matches() && !splitByPowerShell(arg))) {
            return arg;
        }
        return "'" + arg.replaceAll("(['\u2018\u2019\u201A\u201B])", "$1$1") + "'";
    }

    private static boolean splitByPowerShell(String arg) {
        return arg.startsWith("-") && !arg.startsWith("--") && arg.contains(".");
    }

    /**
     * One argument for the shell of the machine the wizard runs on. Unix shells: single quotes. Windows: double
     * quotes, which both cmd and PowerShell accept (single quotes work only in PowerShell).
     */
    static String quote(String arg, boolean windows) {
        boolean bare = windows
                ? SAFE_WINDOWS.matcher(arg).matches() && !splitByPowerShell(arg) && !arg.startsWith("@")
                && !arg.contains(",")
                : SAFE.matcher(arg).matches();
        if (bare) {
            return arg;
        }
        if (windows) {
            return "\"" + arg.replace("\"", "\\\"") + "\"";
        }
        return "'" + arg.replace("'", "'\\''") + "'";
    }
}
