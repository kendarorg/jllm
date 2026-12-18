package org.kendar.llm.evalrunner.docker;

/**
 * The end of a command run in a container.
 *
 * @param rc exit status; null: still running after the timeout
 */
public record Exec(Integer rc, String out, String err) {
}
