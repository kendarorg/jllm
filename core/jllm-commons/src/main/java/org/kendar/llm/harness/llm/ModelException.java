package org.kendar.llm.harness.llm;

import org.kendar.llm.harness.error.HarnessException;

public class ModelException extends HarnessException {
    public ModelException(String message) {
        super(message);
    }

    public ModelException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * The user's spend budget is used up: neither a retry nor another provider would help. The message says so and,
     * when known, when the budget resets.
     */
    public static class BudgetExceeded extends ModelException {
        private final java.time.Instant resetsAt;

        /** @param resetsAt when the budget resets; null when unknown */
        public BudgetExceeded(java.time.Instant resetsAt) {
            super(resetsAt == null ? "budget used up"
                    : "budget used up, resets " + resetsAt.atZone(java.time.ZoneOffset.UTC).toLocalDate());
            this.resetsAt = resetsAt;
        }

        public java.time.Instant resetsAt() {
            return resetsAt;
        }
    }

    /** True when the provider rejected the request because the prompt does not fit the context window. */
    public static boolean isContextOverflow(Throwable e) {
        String m = e == null || e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        return m.contains("too long") || m.contains("context length") || m.contains("context_length")
                || m.contains("maximum context") || m.contains("context window") || m.contains("too many tokens")
                || m.contains("request too large") || m.contains("413");
    }
}
