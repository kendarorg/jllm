package org.kendar.llm.testui;

import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** The templates are compiled in the browser: one that does not compile leaves its place in the page empty. */
public final class UiTemplates {

    private UiTemplates() {
    }

    /**
     * Compiles the template of every component of a folder.
     *
     * @param folder the folder on the class path of the test
     * @param served where the scripts find it, from the top of the web UI: {@code components/}
     * @return the files checked
     */
    public static List<String> compile(UiStub server, String folder, String served) {
        List<String> names;
        try (Stream<Path> files = Files.list(Path.of(UiTemplates.class.getResource(folder).toURI()))) {
            names = files.map(f -> f.getFileName().toString()).filter(f -> f.endsWith(".js")).sorted().toList();
        } catch (IOException | URISyntaxException e) {
            throw new AssertionError(e);
        }
        List<String> broken = new ArrayList<>();
        try (UiPage page = UiPage.component(server, "ApprovalDialog", "{}")) {
            Value compile = page.call("vendor/vue.esm-browser.prod.js", """
                    vue => component => {
                      if (!component.template) return '';
                      try { vue.compile(component.template); return ''; } catch (e) { return String(e); }
                    }""");
            for (String name : names) {
                String error = compile.execute(page.load("/static/" + served + name).getMember("default")).asString();
                if (!error.isEmpty()) broken.add(name + ": " + error);
            }
        }
        assertEquals(List.of(), broken);
        return names;
    }
}
