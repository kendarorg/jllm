package org.kendar.llm.setup.apply;

import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.WizardChoices;

import java.nio.file.Path;
import java.util.List;

/**
 * Where apply writes, resolved from the group 0 choices. CLI writes {@code <dir>/settings.json}; web writes the
 * file-store layout under {@code <dir>/webauth} (the run command passes it as {@code jllm.webauth-dir}); web with SQL
 * writes the SQL store and no files.
 */
record Target(boolean web, Path directory, boolean sql) {

    static final String CLI_SETTINGS = "settings.json";
    static final String WEB_SETTINGS = "stored-settings.json";
    static final String PERMISSIONS = "permissions";
    static final String USERS = "users";

    static Target of(WizardChoices choices) {
        if (choices == null || choices.ui() == null || choices.store() == null || choices.store().kind() == null) {
            throw SetupException.conflict("no_choices", "Finish group 0 (Start) first");
        }
        boolean web = "web".equals(choices.ui());
        if ("sql".equals(choices.store().kind())) {
            if (!web) {
                throw SetupException.badRequest("The CLI writes files only: choose a directory as the store");
            }
            return new Target(true, null, true);
        }
        String dir = choices.store().directory();
        if (dir == null || dir.isBlank()) {
            throw SetupException.conflict("no_directory", "Choose the store directory in group 0");
        }
        return new Target(web, Path.of(dir).toAbsolutePath().normalize(), false);
    }

    Path root() {
        return web ? directory.resolve("webauth") : directory;
    }

    String settingsName() {
        return web ? WEB_SETTINGS : CLI_SETTINGS;
    }

    /** Children of {@link #root()} that apply owns; each is replaced as a whole. */
    List<String> managed() {
        return web ? List.of(settingsName(), PERMISSIONS, USERS, Applier.SKILLS) : List.of(settingsName());
    }

    String describe() {
        return sql ? "SQL store" : root().toString();
    }
}
