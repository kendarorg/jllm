package org.kendar.llm.evalrunner.store;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The committed {@code eval/data} store is consistent: every run with task lines has its run record. */
class StoreDataTest {

    private static final Path DATA = Path.of("..", "..", "eval", "data");

    @Test
    void everyDetailRunHasARunRecord() {
        assumeTrue(Files.isDirectory(DATA), "no eval/data in this checkout");
        List<String> orphans = new ArrayList<>();
        for (String eval : EvalStore.EVALS) {
            EvalStore store = new EvalStore(DATA, eval);
            Set<String> ids = store.read().runs().stream().map(StoredRun::id).collect(Collectors.toSet());
            store.allTasks().keySet().stream().filter(id -> !ids.contains(id)).sorted()
                    .forEach(id -> orphans.add(eval + ": " + id));
        }
        assertEquals(List.of(), orphans, "task lines without a run record in " + DATA.toAbsolutePath().normalize());
    }
}
