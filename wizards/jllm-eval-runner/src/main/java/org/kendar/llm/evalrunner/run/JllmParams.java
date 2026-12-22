package org.kendar.llm.evalrunner.run;

import org.kendar.llm.evalrunner.report.PyFmt;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The CLI settings of one run (everything except the per-task prompt and workdir).
 *
 * @param thinking         {@code --thinking} minimal|low|medium|high; null: the provider's own default
 * @param systemPromptFile path as the CLI sees it (inside the container)
 * @param settingsFile     {@code --settings FILE} as the CLI sees it
 * @param pricing          input/output/cache-read/cache-write, USD per million tokens
 */
public record JllmParams(Limits limits, String provider, String model, String baseUrl, Integer contextTokens,
                         Integer maxTokens, boolean smallModel, String thinking, String systemPromptFile,
                         String settingsFile, Map<String, Double> pricing, List<String> extraArgs) {

    private static final List<String> PRICE_KEYS = List.of("input", "output", "cache-read", "cache-write");

    public JllmParams {
        pricing = Map.copyOf(pricing);
        extraArgs = List.copyOf(extraArgs);
    }

    /** The arguments after the launcher, without {@code --prompt}. */
    public List<String> cliArgs(String workdir, String jsonResult) {
        List<String> args = new ArrayList<>(List.of("--mode", "auto", "--sandbox", "none", "--workdir", workdir));
        if (provider != null && !provider.isEmpty()) {
            args.addAll(List.of("--provider", provider));
        }
        if (model != null && !model.isEmpty()) {
            args.addAll(List.of("--model", model));
        }
        if (baseUrl != null && !baseUrl.isEmpty()) {
            args.addAll(List.of("--base-url", baseUrl));
        }
        if (contextTokens != null && contextTokens != 0) {
            args.addAll(List.of("--context-tokens", contextTokens.toString()));
        }
        if (maxTokens != null && maxTokens != 0) {
            args.addAll(List.of("--max-tokens", maxTokens.toString()));
        }
        if (thinking != null && !thinking.isEmpty()) {
            args.addAll(List.of("--thinking", thinking));
        }
        if (smallModel) {
            args.add("--small-model");
        }
        if (systemPromptFile != null && !systemPromptFile.isEmpty()) {
            args.addAll(List.of("--system-prompt-file", systemPromptFile));
        }
        if (settingsFile != null && !settingsFile.isEmpty()) {
            args.addAll(List.of("--settings", settingsFile));
        }
        for (String key : PRICE_KEYS) {
            if (pricing.containsKey(key)) {
                args.addAll(List.of("--pricing." + key + "-per-million", PyFmt.floatRepr(pricing.get(key))));
            }
        }
        args.addAll(List.of("--max-turns", Integer.toString(limits.maxTurns()), "--timeout", Integer.toString(limits.timeoutSec())));
        args.addAll(List.of("--json-result", jsonResult));
        args.addAll(extraArgs);
        return args;
    }
}
