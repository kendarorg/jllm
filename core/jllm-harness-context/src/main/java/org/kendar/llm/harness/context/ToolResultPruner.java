package org.kendar.llm.harness.context;

/** Rewrites tool results of a finished turn to save context; implemented by the context strategies' helpers. */
public interface ToolResultPruner {

    /**
     * Call after a turn ended. Never throws: a failure leaves the log as it was.
     *
     * @return the number of calls rewritten by this call
     */
    int afterTurn(String chatId);
}
