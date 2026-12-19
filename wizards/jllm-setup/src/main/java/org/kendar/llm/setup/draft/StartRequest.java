package org.kendar.llm.setup.draft;

/**
 * @param source  the start source key ({@link StartSource})
 * @param preset  the preset id, for the {@code preset} source ({@link Presets})
 */
public record StartRequest(String source, String preset, String directory, String jdbcUrl, String user,
                           String password, boolean confirmOverwrite) {
}
