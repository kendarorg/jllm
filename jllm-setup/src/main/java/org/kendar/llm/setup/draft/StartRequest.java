package org.kendar.llm.setup.draft;

public record StartRequest(String source, String directory, String jdbcUrl, String user, String password,
                           boolean confirmOverwrite) {
}
