package org.kendar.llm.web.commons;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.settings.FileSettingsSink;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** The runs kill switch and the disabled users: state, persistence in the settings store, refresh from another node. */
class RunsSwitchTest {

    @TempDir
    Path dir;

    @Test
    void theSwitchKeepsMessageAndFirstTimeAndSurvivesARestart() {
        var sink = new FileSettingsSink(dir.resolve("s.json"));
        RunsSwitch s = new RunsSwitch(sink);
        assertFalse(s.disabled());
        s.disable("cost spike", "admin");
        var since = s.view().since();
        s.disable("still", "admin2"); // a new message keeps the first time
        assertEquals(since, s.view().since());
        assertTrue(s.refusal().contains("Runs are disabled by the administrator: still"));

        RunsSwitch again = new RunsSwitch(new FileSettingsSink(dir.resolve("s.json")));
        assertTrue(again.disabled(), "a restart keeps it");
        assertEquals("still", again.view().message());
        assertEquals("admin2", again.view().by());

        again.enable();
        assertFalse(new RunsSwitch(new FileSettingsSink(dir.resolve("s.json"))).disabled());
        assertTrue(RunsSwitch.none().refusal().contains("disabled"), "text exists even when off");
    }

    @Test
    void asAGateTheSwitchRefusesNonAdministratorsOnly() {
        RunsSwitch s = new RunsSwitch(new FileSettingsSink(dir.resolve("g.json")));
        assertNull(s.refusal(false));
        s.disable("cost", "admin");
        assertTrue(s.refusal(false).contains("cost"));
        assertNull(s.refusal(true), "administrators are never refused");
        s.enable();
        assertNull(s.refusal(false));
    }

    @Test
    void anotherNodeSeesTheChangeAfterRefresh() {
        var a = new RunsSwitch(new FileSettingsSink(dir.resolve("s.json")));
        var b = new RunsSwitch(new FileSettingsSink(dir.resolve("s.json")));
        a.disable(null, "admin");
        assertFalse(b.disabled());
        b.refresh();
        assertTrue(b.disabled());
        assertTrue(b.refusal().endsWith("Your chats stay readable; try again later."));
    }

    @Test
    void disabledUsersAreMirroredAndEnabledAgain() {
        DisabledUsers d = new DisabledUsers(new FileSettingsSink(dir.resolve("u.json")));
        d.disable("rita", "admin", " spam ");
        d.disable("rita", "other", "later"); // the first reason is kept
        assertTrue(d.isDisabled("rita"));
        assertEquals("spam", d.get("rita").orElseThrow().reason());
        assertEquals("admin", d.get("rita").orElseThrow().by());
        assertFalse(d.isDisabled("gus"));
        assertFalse(d.isDisabled(null));

        DisabledUsers again = new DisabledUsers(new FileSettingsSink(dir.resolve("u.json")));
        assertTrue(again.isDisabled("rita"));
        again.enable("rita");
        again.enable("rita"); // idempotent
        assertFalse(new DisabledUsers(new FileSettingsSink(dir.resolve("u.json"))).isDisabled("rita"));
        d.refresh();
        assertFalse(d.isDisabled("rita"));
    }
}
