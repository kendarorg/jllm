package org.kendar.llm.setup.draft;

import org.kendar.llm.setup.SetupException;

import java.util.Arrays;

public enum StartSource {
    LAST_DRAFT("last"),
    DIRECTORY("directory"),
    SQL("sql"),
    PRESET("preset"),
    EMPTY("empty");

    private final String key;

    StartSource(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    public static StartSource parse(String key) {
        return Arrays.stream(values())
                .filter(source -> source.key.equals(key))
                .findFirst()
                .orElseThrow(() -> SetupException.badRequest("Unknown start source: " + key));
    }
}
