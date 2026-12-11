package org.kendar.llm.harness.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessTestSupport;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every standard tool says whether it only reads ({@link ToolKind#READ_ONLY}), edits files ({@link ToolKind#FILE_EDIT})
 * or may change anything ({@link ToolKind#OTHER}): what is not read-only marks the workspace changed, so a snapshot
 * follows the step. The shell counts as possibly changing.
 */
class ToolKindLabelsTest {

    @TempDir
    Path base;

    @Test
    void theStandardToolsAreLabelled() {
        AgentHarness h = new AgentHarnessBuilder().modelClient(new HarnessTestSupport.ScriptedModel())
                .config(HarnessTestSupport.config(base)).build();
        Map<String, ToolKind> expected = Map.of(
                "read_file", ToolKind.READ_ONLY, "glob", ToolKind.READ_ONLY, "grep", ToolKind.READ_ONLY,
                "write_file", ToolKind.FILE_EDIT, "edit_file", ToolKind.FILE_EDIT,
                "bash", ToolKind.OTHER);
        for (var e : expected.entrySet()) {
            HarnessTool t = h.tools().get(e.getKey());
            assertNotNull(t, e.getKey() + " is a standard tool");
            assertEquals(e.getValue(), t.kind(), e.getKey());
        }
        for (HarnessTool t : h.tools().every()) assertNotNull(t.kind(), t.name() + " has no kind");
        // nothing that writes is labelled read-only
        Set<String> writers = Set.of("write_file", "edit_file", "bash", "web_download");
        for (HarnessTool t : h.tools().every()) {
            if (writers.contains(t.name())) assertNotEquals(ToolKind.READ_ONLY, t.kind(), t.name());
        }
    }
}
