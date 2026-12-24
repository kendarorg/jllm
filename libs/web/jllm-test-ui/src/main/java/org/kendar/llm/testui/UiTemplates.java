package org.kendar.llm.testui;

import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
        List<String> names = names(folder);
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

    /**
     * Compiles the {@code pattern} of every input of the components of a folder as a browser does, with the {@code v}
     * flag: a browser ignores one that does not compile, and then checks nothing.
     *
     * @param folder the folder on the class path of the test
     * @param served where the scripts find it, from the top of the web UI: {@code components/}
     * @return the patterns by file, the files without one left out
     */
    public static Map<String, List<String>> patterns(UiStub server, String folder, String served) {
        Map<String, List<String>> found = new TreeMap<>();
        List<String> broken = new ArrayList<>();
        try (UiPage page = UiPage.component(server, "ApprovalDialog", "{}")) {
            Value read = page.call("vendor/vue.esm-browser.prod.js", """
                    () => component => [...(component.template || '').matchAll(/\\spattern="([^"]*)"/g)].map(m => m[1])""");
            Value check = page.call("vendor/vue.esm-browser.prod.js", """
                    () => p => { try { new RegExp('^(?:' + p + ')$', 'v'); return ''; } catch (e) { return String(e); } }""");
            for (String name : names(folder)) {
                Value patterns = read.execute(page.load("/static/" + served + name).getMember("default"));
                for (long i = 0; i < patterns.getArraySize(); i++) {
                    String p = patterns.getArrayElement(i).asString();
                    found.computeIfAbsent(name, n -> new ArrayList<>()).add(p);
                    String error = check.execute(p).asString();
                    if (!error.isEmpty()) broken.add(name + ": " + p + ": " + error);
                }
            }
        }
        assertEquals(List.of(), broken);
        return found;
    }

    private static List<String> names(String folder) {
        try (Stream<Path> files = Files.list(Path.of(UiTemplates.class.getResource(folder).toURI()))) {
            return files.map(f -> f.getFileName().toString()).filter(f -> f.endsWith(".js")).sorted().toList();
        } catch (IOException | URISyntaxException e) {
            throw new AssertionError(e);
        }
    }
}
