package org.kendar.llm.web;

import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiStub;
import org.kendar.llm.testui.UiTemplates;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UiTemplatesTest {

    @Test
    void everyComponentCompiles() {
        List<String> names = UiTemplates.compile(new UiStub(), "/static/components", "components/");
        assertTrue(names.contains("RoleEditor.js"), names.toString());
    }
}
