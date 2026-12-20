package org.kendar.llm.js;

import org.kendar.llm.harness.auth.CallerRoles;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.slf4j.LoggerFactory;

import java.util.Set;

/**
 * Registers {@code run_js} when at least one strategy can run: an in-process engine (GraalJS present, the strategy not
 * blocked by {@code inProcessAllowed=false}) or a contributed provider (e.g. {@code container}). Names no GraalJS type.
 */
final class JsInstaller {

    private JsInstaller() {
    }

    static void install(PluginRegistrar registrar, JsSettings settings, GraalProbe.Result caps) {
        ScriptEngine inProcess = null;
        String reason;
        if (!settings.inProcessAllowed()) {
            reason = "the in-process strategies are blocked by the administrator (inProcessAllowed=false)";
        } else if (!caps.usable()) {
            reason = caps.unusableReason();
        } else {
            InProcess.Opened o = InProcess.open(settings, caps);
            inProcess = o.engine();
            reason = o.reason();
        }
        boolean contributed = !ScriptEngines.shared().strategies().isEmpty();
        if (inProcess == null && !contributed) {
            LoggerFactory.getLogger(JsPlugin.class).warn("Plugin 'js' is disabled, run_js is not available: {}",
                    reason);
            return;
        }
        if (inProcess == null) {
            LoggerFactory.getLogger(JsPlugin.class).info("run_js: no in-process engine ({}); contributed strategies "
                    + "only: {}", reason, ScriptEngines.shared().strategies());
        } else {
            LoggerFactory.getLogger(JsPlugin.class).info("run_js: {}; profile {}", caps.summary(),
                    inProcess.describe());
        }
        registrar.toolNameCheck(ToolLibrary::checkNames);
        var services = registrar.services();
        EngineSelector selector = new EngineSelector(settings, inProcess, reason, ScriptEngines.shared(),
                ctx -> services == null ? Set.of() : services.lookup(CallerRoles.class)
                        .map(c -> c.rolesOf(ctx)).orElse(Set.of()));
        registrar.tool(RunJsTool.create(selector, settings, registrar.catalog(), status(caps, inProcess, reason)));
    }

    /** Edition and profile as the administrator's tool picker shows them. */
    static String status(GraalProbe.Result caps, ScriptEngine inProcess, String reason) {
        if (inProcess == null) return "no in-process engine: " + reason;
        return "edition " + caps.edition().name().toLowerCase(java.util.Locale.ROOT) + ", profile "
                + inProcess.strategy() + ", isolate " + (caps.isolate() ? "available" : "not available");
    }
}
