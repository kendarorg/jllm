package org.kendar.llm.dockerjs;

import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPluginForm;

/** The settings of the plugin in the form of the web UI. */
class DockerJsSettingsFormTest {

    @Test
    void anAdministratorChangesTheImage() {
        try (UiPluginForm form = UiPluginForm.global(new DockerJsPlugin())) {
            form.showsEveryField();
            form.change("image", "acme/scripts:1.2");
            form.refuses("image", "not an image", "must be an image reference");
            form.reset("image");
        }
    }
}
