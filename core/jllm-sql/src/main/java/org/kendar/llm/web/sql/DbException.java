package org.kendar.llm.web.sql;

import org.kendar.llm.harness.error.HarnessException;

/** A database failure, unchecked. */
public class DbException extends HarnessException {

    public DbException(String message, Throwable cause) {
        super(message, cause);
    }
}
