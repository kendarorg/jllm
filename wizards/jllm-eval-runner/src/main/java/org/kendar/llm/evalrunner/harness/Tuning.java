package org.kendar.llm.evalrunner.harness;

/**
 * The model settings of a run, the same for every harness.
 *
 * @param thinking    off, minimal, low, medium or high
 * @param maxOutput   output tokens per model call, at most
 * @param context     context window given to the harness, in tokens
 * @param maxModelLen the model's maximum length: prompt plus output of a call stays within it
 */
public record Tuning(int maxTurns, String thinking, int maxOutput, int context, double temperature, int maxModelLen) {
}
