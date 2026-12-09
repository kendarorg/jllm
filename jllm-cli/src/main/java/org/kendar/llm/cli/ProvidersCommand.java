package org.kendar.llm.cli;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.llm.ProviderSettings;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code /providers}: read-only list of the providers of this session: the configured ones and the built-ins, which
 * one is the default and which is active, the fallback order and, per provider, whether it has a key. A key is only
 * ever reported as present or absent, never shown.
 */
final class ProvidersCommand {

    /** The built-in provider names, usable without a settings entry. */
    static final List<String> BUILT_INS = List.of("anthropic", "openai", "openaiGpt62", "gemini", "grok", "qwen",
            "llamacpp", "ollama", "fake");

    private final AgentHarness harness;
    private final String defaultProvider;

    /** @param defaultProvider the {@code defaultProvider} of the settings, or null */
    ProvidersCommand(AgentHarness harness, String defaultProvider) {
        this.harness = harness;
        this.defaultProvider = defaultProvider;
    }

    static boolean is(String line) {
        return line.strip().equals("/providers");
    }

    /** @param chatId the chat whose user's credentials are reported @return the text to show */
    String run(String chatId) {
        ProviderCatalog catalog = harness.providers();
        String active = harness.currentProvider();
        List<String> out = new ArrayList<>();
        out.add("default: " + (defaultProvider == null ? "none set" : defaultProvider)
                + ", active: " + (active == null ? "-" : active));
        List<String> names = new ArrayList<>(catalog.names());
        for (String b : BUILT_INS) {
            if (names.stream().noneMatch(n -> n.equalsIgnoreCase(b))) names.add(b);
        }
        for (String name : names) {
            ProviderSettings p = catalog.find(name);
            if (p == null) continue;
            boolean configured = catalog.names().contains(name);
            StringBuilder line = new StringBuilder("  ").append(name);
            if (name.equals(active)) line.append(" *");
            line.append(" [").append(configured ? "configured" : "built-in").append("] ");
            line.append(p.effectiveType());
            if (p.model() != null && !p.model().isBlank()) line.append(", model ").append(p.model());
            if (p.baseUrl() != null && !p.baseUrl().isBlank()) line.append(", ").append(p.baseUrl());
            line.append(", order ").append(p.order() == null ? "-" : p.order().toString());
            line.append(", key ").append(keyState(p, chatId));
            if (p.isFast()) line.append(", helper");
            out.add(line.toString());
        }
        out.add("* active. /model switches, /login provider:<name> stores a key, /price shows the prices.");
        return String.join("\n", out);
    }

    private String keyState(ProviderSettings p, String chatId) {
        String own = harness.providerState(chatId, p.name());
        boolean global = p.apiKey() != null && !p.apiKey().isBlank();
        if (!p.perUser()) return global ? "set" : "not set here (environment or none)";
        String state = own.isEmpty() ? "-" : own;
        return "per user (" + p.userAuth() + "), " + state + (global ? ", global key set" : "");
    }
}
