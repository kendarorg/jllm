package org.kendar.llm.web;

import org.graalvm.polyglot.Value;

/** A page of the UI and its user, on a simulated DOM ({@code ui/dom.js}): no layout, no CSS. */
final class UiPage extends UiRuntime {

    private final Value dom;

    private UiPage(UiBackend backend, boolean live) {
        super(backend, live);
        dom = load("/ui/dom.js");
    }

    /** One component of {@code /static/components} with the canned answers of {@code stub}; {@code props} is a JS object. */
    static UiPage component(UiStub stub, String name, String props) {
        UiPage p = new UiPage(stub, false);
        Value vue = p.load("/static/vendor/vue.esm-browser.prod.js");
        Value component = p.load("/static/components/" + name + ".js").getMember("default");
        p.act("mount", vue, component, p.js.eval("js", "(" + props + ")"));
        return p;
    }

    /** The whole application, as {@code index.html} starts it, on a real server. */
    static UiPage application(UiBackend backend) {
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
    void click(String name) {
        act("clickControl", name);
    }

    void clickAt(String selector) {
        act("click", selector);
    }

    /** Replaces the text of a field. */
    void type(String selector, String text) {
        act("type", selector, text);
    }

    void select(String selector, String value) {
        act("select", selector, value);
    }

    /** Presses a key where the focus is. */
    void press(String key) {
        act("press", key);
    }

    void contextMenu(String selector) {
        act("contextMenu", selector);
    }

    /** Clicks the checkbox whose label is, or starts with, that text. */
    void toggle(String label) {
        act("toggle", label);
    }

    boolean checked(String label) {
        return act("isChecked", label).asBoolean();
    }

    boolean checkboxDisabled(String label) {
        return act("isBoxDisabled", label).asBoolean();
    }

    /** What the user answers to the next confirm dialogs: yes unless told otherwise. */
    void answerConfirm(boolean yes) {
        dom.getMember("page").putMember("confirmAnswer", yes);
    }

    /** What the user types in the next prompt dialogs; null cancels them, as unless told otherwise. */
    void answerPrompt(String text) {
        dom.getMember("page").putMember("promptAnswer", text);
    }

    /** The visible text, one line per element, white space squeezed. */
    String text(String selector) {
        return act("textOf", selector).asString();
    }

    String html(String selector) {
        return act("htmlOf", selector).asString();
    }

    String value(String selector) {
        return act("valueOf", selector).asString();
    }

    /** How many elements are visible. */
    int count(String selector) {
        return (int) act("all", selector).getArraySize();
    }

    boolean disabled(String name) {
        return act("isDisabled", name).asBoolean();
    }

    /** The label of the focused element. */
    String focused() {
        return act("focused").asString();
    }

    /** What the page did outside the document, as JSON: reloads, clipboard, confirms, prompts, opened, emitted. */
    String outside(String what) {
        return js.eval("js", "(p, k) => JSON.stringify(p[k])").execute(dom.getMember("page"), what).asString();
    }

    void waitForText(String selector, String text) {
        until("'" + text + "' in " + selector, () -> text(selector).contains(text));
    }

    @Override
    String describe() {
        return "\npage: " + dom.getMember("textOf").execute("body").asString() + super.describe();
    }
}
