package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Group 8: the command that starts the jllm the wizard configured. Built only from the group 0 choices and the
 * target folder. Secrets never appear: the OIDC client secret is an environment reference, and provider keys are
 * never written by the wizard.
 */
public final class RunCommand {

    static final String WEB_JAR = "jllm-web/target/jllm-web-3.0.0-jllm.jar";
    static final String CLI_JAR = "jllm-cli/target/jllm-cli-3.0.0-jllm.jar";
    static final String OIDC_SECRET_ENV = "JLLM_OIDC_CLIENT_SECRET";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_@%+=:,./-]+");
    private static final Pattern SAFE_WINDOWS = Pattern.compile("[A-Za-z0-9_@%+=:,./\\\\-]+");
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().startsWith("windows");

    private RunCommand() {
    }

    /**
     * Optional run choices from group 8.
     *
     * @param port         web server port; null keeps the jllm default
     * @param smallModel   CLI: pass {@code --small-model}
     * @param trustProject CLI: pass {@code --trust-project}
     */
    public record Options(Integer port, boolean smallModel, boolean trustProject) {
        public static Options none() {
            return new Options(null, false, false);
        }
    }

    public static ObjectNode compose(DraftService drafts) {
        return compose(drafts, Options.none());
    }

    public static ObjectNode compose(DraftService drafts, Options options) {
        if (options.port() != null && (options.port() < 1 || options.port() > 65535)) {
            throw SetupException.badRequest("The port must be between 1 and 65535");
        }
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        ArrayNode commands = MAPPER.createArrayNode();
        ObjectNode out = MAPPER.createObjectNode();
        out.set("commands", commands);
        if (target.web()) {
            commands.add(web(choices, target, options));
            if (!target.sql()) {
                commands.add(cli(target, options));
            }
        } else {
            commands.add(cli(target, options));
        }
        return out;
    }

    private static ObjectNode web(WizardChoices choices, Target target, Options options) {
        List<String> args = new ArrayList<>();
        args.add("java");
        args.add("-jar");
        args.add(WEB_JAR);
        if (target.sql()) {
            args.add("--jllm.store=sql");
        } else {
            args.add("--jllm.store=file");
            args.add("--jllm.webauth-dir=" + target.root());
        }
        if (options.port() != null) {
            args.add("--server.port=" + options.port());
        }
        String mode = choices.authMode() == null ? "password" : choices.authMode();
        args.add("--jllm.auth.mode=" + mode);
        List<String> notes = new ArrayList<>();
        if (!"password".equals(mode) && choices.oidc() != null) {
            WizardChoices.Oidc oidc = choices.oidc();
            args.add("--jllm.web.public-url=" + oidc.publicUrl());
            args.add("--jllm.auth.oidc.issuer=" + oidc.issuer());
            args.add("--jllm.auth.oidc.client-id=" + oidc.clientId());
            args.add("--jllm.auth.oidc.client-secret=env:" + OIDC_SECRET_ENV);
            notes.add("Set the environment variable " + OIDC_SECRET_ENV + " to the OIDC client secret before starting.");
        }
        if (target.sql()) {
            notes.add("The SQL connection is set by the SQL starter properties; the wizard does not store it.");
        }
        notes.add("Set the environment variable of every provider API key named by a ${ENV_VAR} reference before starting.");
        return entry("web", args, notes);
    }

    private static ObjectNode cli(Target target, Options options) {
        List<String> args = new ArrayList<>(List.of("java", "-jar", CLI_JAR, "--settings",
                target.root().resolve(target.settingsName()).toString()));
        if (options.smallModel()) {
            args.add("--small-model");
        }
        if (options.trustProject()) {
            args.add("--trust-project");
        }
        return entry("cli", args, List.of("Set the environment variable of every provider API key named by a ${ENV_VAR} reference before starting."));
    }

    private static ObjectNode entry(String solution, List<String> args, List<String> notes) {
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
            out.append(comment).append(note).append(eol);
        }
        out.append(prefix).append(args.stream().map(quoter).reduce((a, b) -> a + " " + b).orElse(""))
                .append(suffix).append(eol);
        return out.toString();
    }

    static String quotePowerShell(String arg) {
        if (SAFE_WINDOWS.matcher(arg).matches()) {
            return arg;
        }
        return "'" + arg.replace("'", "''") + "'";
    }

    /**
     * One argument for the shell of the machine the wizard runs on. Unix shells: single quotes. Windows: double
     * quotes, which both cmd and PowerShell accept (single quotes work only in PowerShell).
     */
    static String quote(String arg, boolean windows) {
        if ((windows ? SAFE_WINDOWS : SAFE).matcher(arg).matches()) {
            return arg;
        }
        if (windows) {
            return "\"" + arg.replace("\"", "\\\"") + "\"";
        }
        return "'" + arg.replace("'", "'\\''") + "'";
    }
}
