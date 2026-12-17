package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;

import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Secret values never enter the draft: a secret-looking entry must be an {@code ${ENV_VAR}} reference, and the value
 * is exported outside jllm. Responses show such entries masked when they are not references.
 */
final class Secrets {

    static final String MASK = "***";
    private static final Pattern ENV_REF = Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*}");
    private static final Pattern SECRET_NAME = Pattern.compile(
            "(?i)(secret|password|passwd|api[-_]?key|apikey|token$|^authorization$|^cookie$)");

    private Secrets() {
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

    /** Every entry whose name looks like a secret must reference an environment variable, inside the value. */
    static void checkEntries(String what, JsonNode entries) {
        if (entries == null || !entries.isObject()) {
            return;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = entries.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            if (isSecretName(entry.getKey()) && !ENV_REF.matcher(entry.getValue().asText()).find()) {
                throw SetupException.badRequest(what + ": '" + entry.getKey() + "' holds a secret, so its value must "
                        + "reference an environment variable such as ${NAME}");
            }
        }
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
                    && !ENV_REF.matcher(value.asText()).find()) {
                entry.setValue(out.textNode(MASK));
            }
        }
        return out;
    }
}
