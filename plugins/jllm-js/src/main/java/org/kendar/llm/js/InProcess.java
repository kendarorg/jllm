package org.kendar.llm.js;

/**
 * The only door to the GraalJS-backed engines. Nothing else on the install and selection path names a GraalJS type, so
 * a host without GraalJS still loads the plugin and can run contributed strategies (e.g. {@code container}); this class
 * is touched only when the probe found GraalJS.
 */
final class InProcess {

    private InProcess() {
    }

    /** @param engine the open engine, or null; @param reason why there is none */
    record Opened(ScriptEngine engine, String reason) {
    }

    /** The engine the {@code engine} setting names on this runtime, or the reason it cannot run. */
    static Opened open(JsSettings settings, GraalProbe.Result caps) {
        JsProfiles.Selection sel = JsProfiles.select(settings, caps);
        if (sel.profile() == null) return new Opened(null, sel.reason());
        return new Opened(new JsSandbox(settings, sel.profile()), null);
    }

    static ScriptEngine open(JsSettings settings) {
        return JsSandbox.open(settings);
    }
}
