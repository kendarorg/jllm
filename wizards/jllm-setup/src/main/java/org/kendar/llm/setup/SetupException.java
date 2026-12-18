package org.kendar.llm.setup;

public class SetupException extends RuntimeException {

    private final int status;
    private final String code;

    public SetupException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static SetupException badRequest(String message) {
        return new SetupException(400, "bad_request", message);
    }

    public static SetupException conflict(String code, String message) {
        return new SetupException(409, code, message);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
