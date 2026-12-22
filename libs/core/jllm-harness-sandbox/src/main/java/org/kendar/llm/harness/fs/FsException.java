package org.kendar.llm.harness.fs;

import org.kendar.llm.harness.error.HarnessException;

/** A file-explorer failure with the HTTP status it maps to (400, 404, 409, 413, 415, 502, 503). */
public class FsException extends HarnessException {
    private final int status;

    public FsException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
