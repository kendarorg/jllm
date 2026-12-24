package org.kendar.llm.workflows;

import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPluginForm;

import java.util.List;

/** The settings of the plugin in the form of the web UI. */
class WorkflowsSettingsFormTest {

    @Test
    void anAdministratorChangesTheSettings() {
        try (UiPluginForm form = UiPluginForm.global(new WorkflowsPlugin())) {
            form.showsEveryField();
            form.change("adminRole", "flow-admin");
            form.change("commandRoles", List.of("dev", "ops"));
            form.change("taskTimeoutSeconds", 60);
            form.refuses("taskTimeoutSeconds", 0, "taskTimeoutSeconds must be positive");
            form.reset("commandRoles");
        }
    }
}
