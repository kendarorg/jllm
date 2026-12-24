package org.kendar.llm.workflowweb;

import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiStub;
import org.kendar.llm.testui.UiTemplates;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UiTemplatesTest {

    @Test
    void everyComponentCompiles() {
        List<String> names = UiTemplates.compile(new UiStub().plugin(new WorkflowWebPlugin()), "/webui/components",
                "plugins/jllm-workflow-web/ui/components/");
        assertTrue(names.contains("FlowsPanel.js"), names.toString());
    }
}
