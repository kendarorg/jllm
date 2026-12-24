package org.kendar.llm.evalrunner.agent;

/**
 * The model settings of a run, the same for every harness.
 *
 * @param thinking    off, minimal, low, medium or high
 * @param maxOutput   output tokens per model call, at most
 * @param context     context window given to the harness, in tokens
 * @param maxModelLen the model's maximum length: prompt plus output of a call stays within it
 */
public record Tuning(int maxTurns, String thinking, int maxOutput, int context, double temperature, int maxModelLen) {

    public static final int DEFAULT_MAX_TURNS = 150;
    public static final String DEFAULT_THINKING = "high";
    public static final int DEFAULT_MAX_OUTPUT = 32768;
    public static final int DEFAULT_CONTEXT = 200000;
    public static final double DEFAULT_TEMPERATURE = 1.0;
    public static final java.util.List<String> THINKING_LEVELS = java.util.List.of("off", "minimal", "low", "medium", "high");
}
