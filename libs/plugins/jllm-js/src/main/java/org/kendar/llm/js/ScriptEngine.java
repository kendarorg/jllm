package org.kendar.llm.js;

/**
 * Something that runs the script of one {@code run_js} call. The in-process engines (GraalJS isolate, constrained)
 * and engines contributed by other plugins (for example a container) implement it. An engine runs the code and carries
 * tool calls to {@link ScriptRequest#policy()}; it does not decide on them. A limit, a timeout or a cancel ends the run
 * with {@code ok = false}; {@code run} does not throw for them.
 */
public interface ScriptEngine extends AutoCloseable {

    /** The strategy id this engine serves, for example {@code isolated} or {@code container}. */
    String strategy();

    /** One line for logs and the tool status. */
    String describe();

    JsResult run(ScriptRequest request);

    @Override
    void close();
}
