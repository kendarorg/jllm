package org.kendar.llm.testui;

import org.graalvm.polyglot.Value;
import org.kendar.llm.harness.plugin.JllmPlugin;
import org.kendar.llm.harness.plugin.MenuItem;

/** A page of the UI and its user, on a simulated DOM ({@code ui/dom.js}): no layout, no CSS. */
public final class UiPage extends UiRuntime {

    private final Value dom;

    private UiPage(UiBackend backend, boolean live) {
        super(backend, live);
        dom = load("/ui/dom.js");
    }

    /** One component of {@code /static/components} with the answers of {@code backend}; {@code props} is a JS object. */
    public static UiPage component(UiBackend backend, String name, String props) {
        return mount(backend, "components/" + name + ".js", props);
    }

    /** The component of a menu item of the plugin; {@code props} as the web UI gives them: {@code me} and {@code param}. */
    public static UiPage screen(UiStub server, JllmPlugin plugin, String item, String props) {
        MenuItem found = plugin.describe().menu().items().stream().filter(i -> i.id().equals(item)).findFirst().orElseThrow();
        return mount(server.plugin(plugin), "plugins/" + plugin.id() + "/ui/" + found.component(), props);
    }

    private static UiPage mount(UiBackend backend, String module, String props) {
        UiPage p = new UiPage(backend, false);
        Value vue = p.load("/static/vendor/vue.esm-browser.prod.js");
        Value component = p.load("/static/" + module).getMember("default");
        p.act("mount", vue, component, p.js.eval("js", "(" + props + ")"));
        return p;
    }

    /** The whole application, as {@code index.html} starts it, on a real server. */
    public static UiPage application(UiBackend backend) {
        UiPage p = new UiPage(backend, true);
        p.load("/static/main.js");
        p.settle();
        return p;
    }

    private Value act(String action, Object... args) {
        settle();
        Value r = dom.getMember(action).execute(args);
        settle();
        return r;
    }

    /** Clicks the visible button, link or tab with that label. */
    public void click(String name) {
        act("clickControl", name);
    }

    public void clickAt(String selector) {
        act("click", selector);
    }

    /** Replaces the text of a field. */
    public void type(String selector, String text) {
        act("type", selector, text);
    }

    public void select(String selector, String value) {
        act("select", selector, value);
    }

    /** Presses a key where the focus is. */
    public void press(String key) {
        act("press", key);
    }

    public void contextMenu(String selector) {
        act("contextMenu", selector);
    }

    /** Clicks the checkbox whose label is, or starts with, that text. */
    public void toggle(String label) {
        act("toggle", label);
    }

    public boolean checked(String label) {
        return act("isChecked", label).asBoolean();
    }

    /** Whether the checkbox is on, for one whose label is not around it. */
    public boolean checkedAt(String selector) {
        return act("isCheckedAt", selector).asBoolean();
    }

    public boolean checkboxDisabled(String label) {
        return act("isBoxDisabled", label).asBoolean();
    }

    /** What the user answers to the next confirm dialogs: yes unless told otherwise. */
    public void answerConfirm(boolean yes) {
        dom.getMember("page").putMember("confirmAnswer", yes);
    }

    /** What the user types in the next prompt dialogs; null cancels them, as unless told otherwise. */
    public void answerPrompt(String text) {
        dom.getMember("page").putMember("promptAnswer", text);
    }

    /** The visible text, one line per element, white space squeezed. */
    public String text(String selector) {
        return act("textOf", selector).asString();
    }

    public String html(String selector) {
        return act("htmlOf", selector).asString();
    }

    public String value(String selector) {
        return act("valueOf", selector).asString();
    }

    /** How many elements are visible. */
    public int count(String selector) {
        return (int) act("all", selector).getArraySize();
    }

    public boolean disabled(String name) {
        return act("isDisabled", name).asBoolean();
    }

    /** The label of the focused element. */
    public String focused() {
        return act("focused").asString();
    }

    /** What the page did outside the document, as JSON: reloads, clipboard, confirms, prompts, opened, emitted. */
    public String outside(String what) {
        return js.eval("js", "(p, k) => JSON.stringify(p[k])").execute(dom.getMember("page"), what).asString();
    }

    public void waitForText(String selector, String text) {
        until("'" + text + "' in " + selector, () -> text(selector).contains(text));
    }

    @Override
    String describe() {
        return "\npage: " + dom.getMember("textOf").execute("body").asString() + super.describe();
    }
}
