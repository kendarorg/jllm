package org.kendar.llm.web;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.testui.UiStub;
import org.kendar.llm.testui.UiTemplates;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class UiTemplatesTest {

    @Test
    void everyComponentCompiles() {
        List<String> names = UiTemplates.compile(new UiStub(), "/static/components", "components/");
        assertTrue(names.contains("RoleEditor.js"), names.toString());
    }

    @Test
    void everyPatternIsOneTheBrowserAccepts() {
        Map<String, List<String>> patterns = UiTemplates.patterns(new UiStub(), "/static/components", "components/");
        assertEquals(Set.of("AdminPanel.js", "ConfigPanel.js", "ProvidersPanel.js", "SkillEditor.js"), patterns.keySet());

        Pattern login = Pattern.compile(patterns.get("AdminPanel.js").get(0));
        List<String> ids = new ArrayList<>(List.of("", "ann-b_1", "a".repeat(64), "a".repeat(65)));
        for (char c = 0; c < 0x250; c++) ids.add(String.valueOf(c));
        for (String id : ids) assertEquals(UserRepository.validId(id), login.matcher(id).matches(), "'" + id + "'");
    }
}
