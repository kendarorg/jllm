package org.kendar.llm.trace;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One line of a trace file.
 *
 * @param ts         when it was written (ISO-8601, UTC); for {@code llm} and {@code tool} the end of the call, the start
 *                   is {@code ts - durationMs}
 * @param type       {@code run_start}, {@code agent_start}, {@code llm}, {@code tool}, {@code agent_end}
 * @param runId      the run (one user turn of the main agent)
 * @param chatId     the chat
 * @param agent      {@code main} or the sub-agent type; null for tool events (the harness does not say)
 * @param depth      agents open when the event was written (0 outside any agent, 1 in the main agent, ...)
 * @param tool       {@code tool} events: the tool name
 * @param durationMs {@code llm} and {@code tool} events; 0 when not measured
 * @param isError    the call or the agent failed
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record TraceEvent(String ts, String type, String runId, String chatId, String agent, int depth, String tool,
                         Long durationMs, Boolean isError, Long inputTokens, Long outputTokens, Long cacheReadTokens,
                         Long cacheCreationTokens) {
}
