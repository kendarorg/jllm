package org.kendar.llm.web;

import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPage;
import org.kendar.llm.testui.UiRuntime;
import org.kendar.llm.testui.UiStub;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** The templates are compiled in the browser: one that does not compile leaves its place in the page empty. */
class UiTemplatesTest {

    @Test
    void everyComponentCompiles() throws Exception {
        List<String> names;
        try (Stream<Path> files = Files.list(Path.of(UiRuntime.class.getResource("/static/components").toURI()))) {
            names = files.map(f -> f.getFileName().toString()).filter(f -> f.endsWith(".js")).sorted().toList();
        }
        assertTrue(names.contains("RoleEditor.js"), names.toString());
        List<String> broken = new ArrayList<>();
        try (UiPage page = UiPage.component(new UiStub(), "ApprovalDialog", "{}")) {
            Value compile = page.call("vendor/vue.esm-browser.prod.js", """
                    vue => component => {
                      if (!component.template) return '';
                      try { vue.compile(component.template); return ''; } catch (e) { return String(e); }
                    }""");
            for (String name : names) {
                String error = compile.execute(page.load("/static/components/" + name).getMember("default")).asString();
                if (!error.isEmpty()) broken.add(name + ": " + error);
            }
        }
        assertEquals(List.of(), broken);
    }
}
