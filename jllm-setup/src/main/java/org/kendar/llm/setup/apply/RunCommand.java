package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

    private RunCommand() {
    }

    public static ObjectNode compose(DraftService drafts) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        ArrayNode commands = MAPPER.createArrayNode();
        ObjectNode out = MAPPER.createObjectNode();
        out.set("commands", commands);
        if (target.web()) {
            commands.add(web(choices, target));
        } else {
            commands.add(cli(target));
        }
        return out;
    }

    private static ObjectNode web(WizardChoices choices, Target target) {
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
        String mode = choices.authMode() == null ? "password" : choices.authMode();
        args.add("--jllm.auth.mode=" + mode);
        List<String> notes = new ArrayList<>();
        if (!"password".equals(mode) && choices.oidc() != null) {
            WizardChoices.Oidc oidc = choices.oidc();
            args.add("--jllm.web.public-url=" + oidc.publicUrl());
            args.add("--jllm.auth.oidc.issuer=" + oidc.issuer());
            args.add("--jllm.auth.oidc.client-id=" + oidc.clientId());
            args.add("--jllm.auth.oidc.client-secret=env:" + OIDC_SECRET_ENV);
            notes.add("Export " + OIDC_SECRET_ENV + " with the OIDC client secret before starting.");
        }
        if (target.sql()) {
            notes.add("The SQL connection is set by the SQL starter properties; the wizard does not store it.");
        }
        notes.add("Export every provider API key named by a ${ENV_VAR} reference before starting.");
        return entry("web", args, notes);
    }

    private static ObjectNode cli(Target target) {
        List<String> args = List.of("java", "-jar", CLI_JAR, "--settings",
                target.directory().resolve(Target.CLI_SETTINGS).toString());
        return entry("cli", args, List.of("Export every provider API key named by a ${ENV_VAR} reference before starting."));
    }

    private static ObjectNode entry(String solution, List<String> args, List<String> notes) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("solution", solution);
        out.put("command", args.stream().map(RunCommand::quote).reduce((a, b) -> a + " " + b).orElse(""));
        out.set("notes", MAPPER.valueToTree(notes));
        return out;
    }

    static String quote(String arg) {
        if (SAFE.matcher(arg).matches()) {
            return arg;
        }
        return "'" + arg.replace("'", "'\\''") + "'";
    }
}
