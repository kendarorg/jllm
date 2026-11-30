package org.kendar.llm.harness.settings;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.util.Wildcard;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code ${ENV_VAR}} references of a settings document. A settings file is expanded with the environment of the
 * harness process, so a reference decides which variable ends up in a URL, a header or a prompt: whoever writes the
 * document must only reference variables meant for it.
 */
public final class EnvReferences {

    /**
     * The variables an administrator of a web host may reference: model keys and the {@code JLLM_PROVIDER_*} family.
     * {@code *_API_KEY} and {@code *_API_TOKEN} also match keys that belong to other things on the same host (for
     * instance {@code STRIPE_API_KEY}); on a shared host prefer {@code JLLM_PROVIDER_*} alone.
     */
    public static final List<String> DEFAULT_ALLOW = List.of("*_API_KEY", "*_API_TOKEN", "JLLM_PROVIDER_*");

    private static final Pattern ENV = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    private EnvReferences() {
    }

    /** Every variable name referenced by a string anywhere in the tree, in order, without repeats. */
    public static Set<String> names(JsonNode tree) {
        Set<String> out = new LinkedHashSet<>();
        names(tree, out);
        return out;
    }

    /** Adds to {@code into} every variable name referenced by a string anywhere in the tree. */
    public static void names(JsonNode node, Set<String> into) {
        if (node == null) return;
        if (node.isTextual()) {
            names(node.asText(), into);
        } else {
            node.forEach(c -> names(c, into));
        }
    }

    /** The variable names referenced by {@code text}. */
    public static void names(String text, Set<String> into) {
        Matcher m = ENV.matcher(text);
        while (m.find()) into.add(m.group(1));
    }

    /**
     * Refuses a document that references a variable the patterns ({@link Wildcard}) do not list. The answer does not
     * depend on whether the variable exists, so it cannot be used to find out what the server has.
     *
     * @throws IllegalArgumentException naming the first variable not allowed
     */
    public static void check(JsonNode tree, List<String> allow) {
        List<String> patterns = allow == null ? List.of() : allow;
        for (String name : names(tree)) {
            if (!Wildcard.matchesAny(patterns, name)) {
                throw new IllegalArgumentException("The environment variable " + name + " may not be referenced in "
                        + "the settings: only the names allowed by jllm.admin.provider-env-allow");
            }
        }
    }
}
