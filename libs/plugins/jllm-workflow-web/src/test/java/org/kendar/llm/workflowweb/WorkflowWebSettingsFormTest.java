package org.kendar.llm.workflowweb;

import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPluginForm;

/** The settings of the plugin in the form of the web UI. */
class WorkflowWebSettingsFormTest {

    @Test
    void anAdministratorChangesTheSweepPeriod() {
        try (UiPluginForm form = UiPluginForm.global(new WorkflowWebPlugin())) {
            form.showsEveryField();
            form.change("sweepSeconds", 2.5);
            form.refuses("sweepSeconds", 0, "sweepSeconds must be positive");
            form.reset("sweepSeconds");
        }
    }
}
