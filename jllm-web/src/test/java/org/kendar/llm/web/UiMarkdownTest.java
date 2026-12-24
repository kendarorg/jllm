package org.kendar.llm.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kendar.llm.testui.UiRuntime;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/** {@code static/markdown.js}: model output becomes HTML of the page, so nothing of it may pass as markup. */
class UiMarkdownTest {

    private final UiRuntime ui = new UiRuntime(new UiStub(), false);

    @AfterEach
    void close() {
        ui.close();
    }

    private String render(String md) throws Exception {
        return ui.call("markdown.js", "m => m.renderMarkdown(" + new ObjectMapper().writeValueAsString(md) + ")").asString();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<script>alert(1)</script>", "# <img src=x onerror=alert(1)>", "- <b onclick=x>a</b>", "> <iframe src=x>",
            "`<svg onload=x>`", "```\n</code></pre><script>x</script>\n```", "```\"><script>\nx\n```",
            "|<script>|b|\n|---|---|\n|<img src=x>|d|", "[<img src=x>](https://a.test)"})
    void rawHtmlIsEscaped(String md) throws Exception {
        String html = render(md);
        assertFalse(html.matches("(?s).*<(script|img|svg|iframe|b)[\\s>].*"), html);
        assertTrue(html.contains("&lt;") || md.startsWith("```\""), html);
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", "JaVaScRiPt:alert(1)", "data:text/html,x", "vbscript:x", "//evil.test", "/api/logout"})
    void onlyWebAndMailLinksAreMade(String url) throws Exception {
        assertFalse(render("[click](" + url + ")").contains("<a "), url);
        assertFalse(render("![click](" + url + ")").contains("<a "), url);
    }

    @Test
    void aLinkCannotLeaveItsAttribute() throws Exception {
        String html = render("[x](https://a.test/\"onmouseover=\"alert(1))");
        assertFalse(html.contains("\"onmouseover"), html);
        assertTrue(html.contains("&quot;onmouseover"), html);
    }

    @Test
    void linksOpenOutsideThePageAndImagesNeverLoad() throws Exception {
        assertEquals("<p><a href=\"https://a.test\" rel=\"noopener noreferrer\" target=\"_blank\">a</a></p>", render("[a](https://a.test)"));
        String image = render("![logo](https://a.test/l.png)");
        assertFalse(image.contains("<img"), image);
        assertTrue(image.contains(">logo</a>"), image);
    }

    @Test
    void blocks() throws Exception {
        assertEquals("<h3>T</h3>", render("# T ##"));
        assertEquals("<p>a<br>b</p>\n<p><strong>c</strong> <em>d</em> <del>e</del></p>", render("a\nb\n\n**c** *d* ~~e~~"));
        assertEquals("<ul><li>a<ul><li>b</li></ul></li><li>c</li></ul>", render("- a\n  - b\n- c").replace("\n", ""));
        assertTrue(render("- [x] done").contains("<input type=\"checkbox\" disabled checked> done"));
        assertTrue(render("|a|b|\n|:-:|--:|\n|1|2|").contains("<td class=\"al-c\">1</td><td class=\"al-r\">2</td>"));
        String code = render("```java\n**a** < b\n```");
        assertTrue(code.contains("<code class=\"lang-java\">**a** &lt; b</code>"), code);
        assertTrue(code.contains("class=\"code-copy\""), code);
    }

    @Test
    void anOpenFenceOfAStreamedAnswerIsCodeAlready() throws Exception {
        assertTrue(render("```\nint a").contains("<code>int a</code>"));
    }

    @Test
    void hugeTextIsPlain() throws Exception {
        String html = render("**a** <b>".repeat(30_000));
        assertFalse(html.contains("<strong>"));
        assertFalse(html.contains("<b>"));
    }
}
