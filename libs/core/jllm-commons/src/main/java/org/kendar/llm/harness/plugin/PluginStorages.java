package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/** The host's plugin storage, one {@link PluginStorage} per plugin id. Published in the {@link ServiceRegistry}. */
public interface PluginStorages {
    PluginStorage forPlugin(String pluginId);

    /** One stored document of an owner. */
    record Doc(String plugin, String collection, String id, JsonNode doc) {
    }

    /**
     * Every document the owner has, in every plugin and collection (data export of a user).
     *
     * @throws UnsupportedOperationException when this storage cannot enumerate its plugins
     */
    default List<Doc> documentsOf(String owner) {
        throw new UnsupportedOperationException("This plugin storage cannot list the documents of an owner");
    }

    /**
     * Deletes every document the owner has, in every plugin and collection (user delete). Idempotent.
     *
     * @return the number of documents removed
     * @throws UnsupportedOperationException when this storage cannot enumerate its plugins
     */
    default int deleteOwner(String owner) {
        throw new UnsupportedOperationException("This plugin storage cannot delete the documents of an owner");
    }

    /** One stored document with its owner (backup). */
    record Entry(String owner, String plugin, String collection, String id, JsonNode doc) {
    }

    /**
     * Every document of every owner, plugin and collection (backup).
     *
     * @throws UnsupportedOperationException when this storage cannot enumerate its plugins
     */
    default List<Entry> allDocuments() {
        throw new UnsupportedOperationException("This plugin storage cannot list all its documents");
    }
}
