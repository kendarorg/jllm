package org.kendar.llm.harness.settings;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.List;

/**
 * A provider whose configuration is not on a project or chat directory: a database or a server-only directory. The only
 * kind a web host accepts. It can be written (by the administrators and the one-time import).
 */
public interface VirtualConfigProvider extends ConfigProvider {

    /**
     * Replaces the global settings document, the one gate every writer goes through (the administration, the
     * one-time import).
     *
     * @throws IllegalArgumentException when it names a file ({@link PathSettings#check}) or references an
     *                                  environment variable that {@link #envAllow()} does not list
     *                                  ({@link EnvReferences#check})
     */
    default void putSettings(JsonNode tree) {
        EnvReferences.check(tree, envAllow());
        storeSettings(tree);
    }

    /** Persists a settings document that {@link #putSettings} accepted. */
    void storeSettings(JsonNode tree);

    /** The environment variable names (exact, or with {@code *}) a stored settings document may reference. */
    List<String> envAllow();

    /** Replaces {@link #envAllow()}; from the host configuration, before any writer runs. */
    void envAllow(List<String> patterns);

    /** The global settings document; an empty object when there is none. */
    JsonNode settingsDocument();

    /** What the provider keeps on the local disk (the SQLite file, its directory); empty for a remote database. */
    List<Path> serverPaths();

    /** A short name for logs. */
    String describe();
}
