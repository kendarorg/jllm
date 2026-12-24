package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Secret values never enter the draft: a secret-looking entry must be an {@code ${ENV_VAR}} reference, and the value
 * is exported outside jllm. Responses show such entries masked when they are not references.
 */
public final class Secrets {

    static final String MASK = "***";
    private static final Pattern ENV_REF = Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*}");
    /** {@code env:NAME}, how plugin settings name a variable: the name is not a secret. */
    private static final Pattern ENV_NAME = Pattern.compile("env:([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern SECRET_NAME = Pattern.compile(
            "(?i)(secret|password|passwd|api[-_]?key|token$|^authorization$|^cookie$)");

    private Secrets() {
    }

    private static boolean reference(String value) {
        return ENV_REF.matcher(value).find() || ENV_NAME.matcher(value).matches();
    }

    /** Whether a value is still the mask of a secret instead of the secret. */
    static boolean hidden(String name, JsonNode value) {
        return value.isTextual() && isSecretName(name) && MASK.equals(value.asText());
    }

    /** The variables named by {@code env:NAME} values, at any depth, sorted. */
    public static Set<String> envNames(JsonNode node) {
        Set<String> out = new TreeSet<>();
        if (node == null) {
            return out;
        }
        if (node.isTextual()) {
            Matcher m = ENV_NAME.matcher(node.asText());
            if (m.matches()) {
                out.add(m.group(1));
            }
        }
        node.forEach(child -> out.addAll(envNames(child)));
        return out;
    }

    static boolean isSecretName(String name) {
        return SECRET_NAME.matcher(name).find();
    }

    static void requireRef(String what, String value) {
        if (value == null || !ENV_REF.matcher(value).matches()) {
            throw SetupException.badRequest(what + " must be an ${ENV_VAR} reference, for example ${ANTHROPIC_API_KEY}. "
                    + "Export the real value in your shell outside jllm");
        }
    }

    /**
     * Every entry whose name looks like a secret must reference an environment variable, inside the value. A literal
     * already in the draft (imported from the source) is accepted unchanged, so the entry stays editable; the review
     * step lists it.
     *
     * @param stored the same entries as the draft holds them; null when new
     */
    static void checkEntries(String what, JsonNode entries, JsonNode stored) {
        if (entries == null || !entries.isObject()) {
            return;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = entries.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            if (MASK.equals(entry.getValue().asText())) {
                throw SetupException.badRequest(what + ": '" + entry.getKey() + "' is hidden (" + MASK + ") and was not "
                        + "found in the draft to keep: enter an ${ENV_VAR} reference");
            }
            boolean unchanged = stored != null && entry.getValue().equals(stored.get(entry.getKey()));
            if (isSecretName(entry.getKey()) && !unchanged && !ENV_REF.matcher(entry.getValue().asText()).find()) {
                throw SetupException.badRequest(what + ": '" + entry.getKey() + "' holds a secret, so its value must "
                        + "reference an environment variable such as ${NAME}");
            }
        }
    }

    /**
     * A copy of {@code incoming} where every value shown masked is put back from {@code stored}, the entry of the same
     * name in the draft, at the same place. A masked value with nothing to restore is left masked, and refused by
     * {@link #checkEntries}.
     */
    static ObjectNode restoreMasked(ObjectNode incoming, JsonNode stored) {
        ObjectNode out = incoming.deepCopy();
        if (stored == null || !stored.isObject()) {
            return out;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = out.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            JsonNode value = entry.getValue();
            JsonNode before = stored.get(entry.getKey());
            if (value.isObject()) {
                entry.setValue(restoreMasked((ObjectNode) value, before));
            } else if (value.isTextual() && MASK.equals(value.asText()) && before != null && before.isTextual()) {
                entry.setValue(before);
            }
        }
        return out;
    }

    /** The draft entry of {@code list} named {@code name}; null when there is none. */
    static JsonNode named(JsonNode list, String name) {
        if (list == null || !list.isArray() || name == null) {
            return null;
        }
        for (JsonNode entry : list) {
            if (name.equals(entry.path("name").asText(null))) {
                return entry;
            }
        }
        return null;
    }

    /** Where a secret-looking value is a literal, not a reference, as dotted paths under {@code prefix}. */
    public static List<String> literals(JsonNode node, String prefix) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isObject()) {
            return out;
        }
        node.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            String path = prefix + "." + entry.getKey();
            if (value.isObject()) {
                out.addAll(literals(value, path));
            } else if (value.isTextual() && isSecretName(entry.getKey()) && !value.asText().isBlank()
                    && !reference(value.asText())) {
                out.add(path);
            }
        });
        return out;
    }

    /** A copy where every secret-looking text value that is not a reference is masked, at any depth. */
    static JsonNode masked(JsonNode node) {
        if (node == null || !node.isObject()) {
            return node;
        }
        ObjectNode out = ((ObjectNode) node).deepCopy();
        for (Iterator<Map.Entry<String, JsonNode>> it = out.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            JsonNode value = entry.getValue();
            if (value.isObject()) {
                entry.setValue(masked(value));
            } else if (value.isTextual() && isSecretName(entry.getKey())
                    && !reference(value.asText())) {
                entry.setValue(out.textNode(MASK));
            }
        }
        return out;
    }
}
