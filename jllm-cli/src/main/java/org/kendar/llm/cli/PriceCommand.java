package org.kendar.llm.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.llm.ModelPricing;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.settings.SettingsSink;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code /price [provider [input output cacheRead cacheWrite reasoning | clear]]}: the prices of the providers in USD per 1M
 * tokens. Without arguments it lists them, with a provider it shows it, with numbers it sets and saves them in the
 * user's settings file (through the {@link SettingsSink}, which reloads the running providers), {@code clear} removes
 * them. A {@code -} leaves a price unset. The session entry ({@code custom}) is changed for this session only.
 */
final class PriceCommand {

    private static final String SESSION_ALIAS = "custom";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AgentHarness harness;
    private final SettingsSink sink;

    PriceCommand(AgentHarness harness, SettingsSink sink) {
        this.harness = harness;
        this.sink = sink;
    }

    static boolean is(String line) {
        String s = line.strip();
        return s.equals("/price") || s.startsWith("/price ");
    }

    /** The provider an argument starts with and what follows it. */
    private record Target(String name, String rest) {
    }

    /** @param line the whole line, {@code /price} included @return the text to show */
    String run(String line) {
        String arg = line.strip().substring("/price".length()).strip();
        ProviderCatalog catalog = harness.providers();
        if (arg.isEmpty()) {
            List<String> out = new ArrayList<>();
            for (String name : catalog.names()) {
                var provider = catalog.find(name); // null: removed meanwhile
                if (provider != null) out.add(name + ": " + show(provider.pricing()));
            }
            out.add("USD per 1M tokens: input, output, cache read, cache write, reasoning. /price <provider> <input> <output> "
                    + "[cacheRead] [cacheWrite] [reasoning] sets, /price <provider> clear removes.");
            return String.join("\n", out);
        }
        Target target = targetOf(catalog, arg);
        if (target == null) {
            return "Unknown provider '" + arg.split("\\s+")[0] + "' (known: " + String.join(", ", catalog.names()) + ")";
        }
        String name = target.name();
        if (target.rest().isEmpty()) return name + ": " + show(catalog.find(name).pricing());
        ModelPricing pricing = null;
        if (!target.rest().equals("clear")) {
            String[] t = target.rest().split("\\s+");
            if (t.length > 5) return "Too many prices: input output cacheRead cacheWrite reasoning";
            Double[] v = new Double[5];
            try {
                for (int i = 0; i < t.length; i++) v[i] = parsePrice(t[i]);
                pricing = ModelPricing.fromPerMillion(v[0], v[1], v[2], v[3], v[4]);
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
            if (pricing.isEmpty()) pricing = null;
        }
        return apply(catalog, name, pricing);
    }

    private String apply(ProviderCatalog catalog, String name, ModelPricing pricing) {
        if (ProviderCatalog.CUSTOM.equals(name)) {
            catalog.setCustom(withPricing(catalog.find(name), pricing));
            return name + ": " + show(pricing) + " (this session only)";
        }
        ArrayNode list = sink.get("providers").filter(JsonNode::isArray).map(n -> (ArrayNode) n)
                .orElseGet(MAPPER::createArrayNode);
        ObjectNode entry = null;
        for (JsonNode n : list) {
            if (n instanceof ObjectNode o && name.equals(o.path("name").asText())) entry = o;
        }
        if (entry == null) {
            if (catalog.names().contains(name)) {
                return "Provider '" + name + "' is defined in the project or --settings file, not in "
                        + sink.origin() + ": change its pricing there";
            }
            if (pricing == null) return name + ": " + show(null);
            entry = list.addObject(); // a built-in provider: its name is all the entry needs
            entry.put("name", name);
        }
        if (pricing == null) entry.remove("pricing");
        else entry.set("pricing", MAPPER.valueToTree(pricing));
        try {
            sink.put("providers", list); // reloads the running providers
        } catch (RuntimeException e) { // boundary: a settings file that cannot be written is told, not fatal
            return "Cannot save " + sink.origin() + ": " + e.getMessage();
        }
        ProviderSettings now = harness.providers().find(name);
        return name + ": " + show(now == null ? null : now.pricing()) + " (saved in " + sink.origin() + ")";
    }

    /** The provider the argument starts with (the longest known name, or {@code custom}), or null. */
    private static Target targetOf(ProviderCatalog catalog, String arg) {
        String best = null;
        for (String n : catalog.names()) {
            if ((arg.equals(n) || arg.startsWith(n + " ")) && (best == null || n.length() > best.length())) best = n;
        }
        if (best != null) return new Target(best, arg.substring(best.length()).strip());
        String first = arg.split("\\s+")[0];
        String rest = arg.substring(first.length()).strip();
        if (first.equals(SESSION_ALIAS) && catalog.find(ProviderCatalog.CUSTOM) != null) {
            return new Target(ProviderCatalog.CUSTOM, rest);
        }
        ProviderSettings builtIn = catalog.find(first);
        return builtIn == null ? null : new Target(builtIn.name(), rest);
    }

    private static ProviderSettings withPricing(ProviderSettings p, ModelPricing pricing) {
        return new ProviderSettings(p.name(), p.type(), p.baseUrl(), p.apiKey(), p.model(), p.maxTokens(),
                p.maxRetries(), p.timeoutSeconds(), p.streamIdleSeconds(), p.requireApiKey(), p.useMaxCompletionTokens(), p.contextTokens(),
                p.smallModel(), p.temperature(), p.order(), p.thinking(), p.stream(), p.userAuth(), p.oauth(),
                p.allowGlobalFallback(), p.headers(), p.fast(), p.grounding(), pricing, p.latencyMs(), p.provisioned(), p.cacheControl());
    }

    /**
     * One price in USD per 1M tokens: a finite number >= 0, or {@code -} for no price.
     *
     * @throws IllegalArgumentException for anything else
     */
    static Double parsePrice(String text) {
        String s = text.strip();
        if (s.equals("-")) return null;
        String bad = "Not a price: '" + s + "' (USD per 1M tokens, a number >= 0, or - for none)";
        double v;
        try {
            v = Double.parseDouble(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(bad);
        }
        if (Double.isNaN(v) || Double.isInfinite(v) || v < 0) throw new IllegalArgumentException(bad);
        return v;
    }

    private static String show(ModelPricing p) {
        if (p == null || p.isEmpty()) return "unpriced";
        return "input " + num(p.inputPerMillion()) + ", output " + num(p.outputPerMillion()) + ", cache read "
                + num(p.cacheReadPerMillion()) + ", cache write " + num(p.cacheCreationPerMillion())
                + (p.reasoningPerMillion() == null ? "" : ", reasoning " + num(p.reasoningPerMillion()));
    }

    private static String num(Double v) {
        return v == null ? "-" : BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
