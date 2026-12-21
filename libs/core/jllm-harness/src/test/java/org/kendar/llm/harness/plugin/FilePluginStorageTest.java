package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link PluginStorages#allDocuments} on the file storage (the backup lists everything). */
class FilePluginStorageTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path tmp;

    @Test
    void allDocumentsListsEveryOwnerPluginAndCollectionWithDecodedNames() throws Exception {
        FilePluginStorage s = new FilePluginStorage(tmp.resolve("plugins"), M);
        assertTrue(s.allDocuments().isEmpty(), "nothing stored, nothing listed (and no folder needed)");
        s.forPlugin("p2").put("bob", "runs", "r1", M.readTree("{\"v\":1}"));
        s.forPlugin("p1").put("alice", "flows", "fé 1", M.readTree("{\"v\":2}"));
        s.forPlugin("p1").put(PluginStorage.GLOBAL, "flows", "g", M.readTree("{\"v\":3}"));
        var all = s.allDocuments();
        assertEquals(List.of("p1/_global/flows/g", "p1/alice/flows/fé 1", "p2/bob/runs/r1"),
                all.stream().map(e -> e.plugin() + "/" + e.owner() + "/" + e.collection() + "/" + e.id()).toList());
        assertEquals(2, all.get(1).doc().path("v").asInt());
    }
}
