package org.kendar.llm.evalrunner;

/** An error the API answers with a status, a code and a message for the user. */
public final class RunnerException extends RuntimeException {

    private final int status;
    private final String code;

    public RunnerException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static RunnerException badRequest(String message) {
        return new RunnerException(400, "bad_request", message);
    }

    public static RunnerException notFound(String message) {
        return new RunnerException(404, "not_found", message);
    }

    public static RunnerException conflict(String message) {
        return new RunnerException(409, "conflict", message);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
