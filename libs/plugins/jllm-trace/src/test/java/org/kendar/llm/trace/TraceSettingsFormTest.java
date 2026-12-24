package org.kendar.llm.trace;

import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPluginForm;

/** The settings of the plugin in the form of the web UI. */
class TraceSettingsFormTest {

    @Test
    void anAdministratorChangesTheDirectory() {
        try (UiPluginForm form = UiPluginForm.global(new TracePlugin())) {
            form.showsEveryField();
            form.change("dir", "traces/web");
            // no system has this character in a path
            form.refuses("dir", "a\0b", "is not a valid path");
            form.reset("dir");
        }
    }
}
