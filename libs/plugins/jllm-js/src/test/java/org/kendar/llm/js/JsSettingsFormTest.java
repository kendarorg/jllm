package org.kendar.llm.js;

import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPluginForm;

/** The settings of the plugin in the forms of the web UI. */
class JsSettingsFormTest {

    @Test
    void anAdministratorChangesTheSettings() {
        try (UiPluginForm form = UiPluginForm.global(new JsPlugin())) {
            form.showsEveryField();
            form.change("strategy", "container");
            form.change("maxInnerCalls", 50);
            form.change("fileJail", false);
            form.change("maxRunAllocatedBytes", "512MB");
            form.change("engine", "constrained");
            form.change("heapKillRatio", 0.5);
            form.reset("engine");
            form.refuses("strategy", "no such thing", "expected a strategy id");
            form.refuses("heapKillRatio", 0, "must be above 0");
        }
    }

    @Test
    void aRoleHasItsOwnStrategy() {
        try (UiPluginForm form = UiPluginForm.role(new JsPlugin())) {
            form.showsEveryField();
            form.change("strategy", "container");
            form.reset("strategy");
            form.refuses("strategy", "no such thing", "expected a strategy id");
        }
    }
}
