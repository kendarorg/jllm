package org.kendar.llm.harness.settings;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.kendar.llm.harness.util.EnvWhitelist;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * What a project settings file may define only with the user's consent: local processes (stdio MCP servers, stop
 * hooks), OAuth blocks that decide where a token is sent, literal client secrets and the token store. Applied to the
 * merged settings tree by {@link HarnessSettingsLoader#loadLayered}; what is defined by another layer too counts as
 * the user's own and is kept.
 */
public final class ProjectTrustFilter {

    /** Name prefix under which a project REST API with oauth is asked about and remembered in {@link FolderTrust}. */
    public static final String OAUTH_TRUST_PREFIX = "oauth:api:";
    /** Name prefix under which a project provider with per-user authentication is asked about and remembered. */
    public static final String PROVIDER_TRUST_PREFIX = "auth:provider:";
    /** Name under which a project stop hook is asked about and remembered in {@link FolderTrust}. */
    public static final String STOP_HOOK_TRUST_PREFIX = "stop-hook:";

    /** Name prefix under which a loosening setting is asked about ({@code loosen:<key>}), see {@link #LOOSENING_KEYS}. */
    public static final String LOOSEN_TRUST_PREFIX = "loosen:";
    /** The pseudo key of a project {@code .jllm/SYSTEM.md}, which replaces the built-in system prompt. */
    public static final String SYSTEM_MD_KEY = "SYSTEM.md";
    /**
     * The project settings that can loosen what the user set globally; they apply only once approved for the folder
     * ({@link FolderTrust#approveLoosening}), also when the folder is trusted. A trailing {@code .*} covers every
     * setting below the prefix.
     */
    public static final List<String> LOOSENING_KEYS = List.of("permissions.allow", "permissions.ask", "sandbox.*",
            "output.taintGating", "output.taintDocuments", "output.sanitize", "web.*", "whitelistedEnvVars", "toolsWhitelistedEnvVars",
            SYSTEM_MD_KEY);

    private static final Pattern ENV_ONLY = Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*}");

    private ProjectTrustFilter() {
    }

    /**
     * Applies every rule to {@code merged}.
     *
     * @param projectTree the project layer alone
     * @param others      the other layers
     * @throws IllegalArgumentException for a literal OAuth client secret in the project layer
     */
    static void apply(ObjectNode merged, JsonNode projectTree, List<JsonNode> others, Path projectDir,
                      FolderTrust.Prompt prompt, FolderTrust trust, Consumer<String> warn) {
        dropUntrustedProjectServers(merged, projectTree, others, projectDir, prompt, trust, warn);
        dropUntrustedProjectHooks(merged, projectTree, others, projectDir, prompt, trust, warn);
        refuseLiteralSecrets(projectTree);
        projectTokenStore(merged, projectTree, others, warn);
        dropUntrustedProjectOAuth(merged, projectTree, others, projectDir, prompt, trust, warn);
        dropUntrustedProjectProviders(merged, projectTree, others, projectDir, prompt, trust, warn);
        projectTrustedProjects(merged, projectTree, others, warn);
        dropUnapprovedLoosenings(merged, projectTree, others, projectDir, prompt, trust, warn);
    }

    /** One project setting that loosens the other layers: what to show, and how to put the other layers' value back. */
    private record Loosening(String key, String diff, Runnable revert) {
    }

    /** {@code trustedProjects} (the folders that run unattended) comes from the user's layers only. */
    static void projectTrustedProjects(ObjectNode merged, JsonNode projectTree, List<JsonNode> others,
                                       Consumer<String> warn) {
        if (!projectTree.has("trustedProjects")) return;
        warn.accept("trustedProjects in the project settings ignored: it is read from the user settings only");
        JsonNode kept = null;
        for (JsonNode t : others) if (t.has("trustedProjects")) kept = t.get("trustedProjects");
        if (kept == null) merged.remove("trustedProjects");
        else merged.set("trustedProjects", kept.deepCopy());
    }

    /**
     * Puts back the value of the other layers for every project setting of {@link #LOOSENING_KEYS} that loosens it
     * (tightening applies silently) and that the user did not approve for this folder: asked once (name
     * {@link #LOOSEN_TRUST_PREFIX} + key, the question is the diff), approval remembered in the folder's record. With
     * no one to ask the loosening is dropped.
     */
    static void dropUnapprovedLoosenings(ObjectNode merged, JsonNode projectTree, List<JsonNode> others,
                                         Path projectDir, FolderTrust.Prompt prompt, FolderTrust trust,
                                         Consumer<String> warn) {
        JsonNode baseline = null;
        for (JsonNode t : others) {
            baseline = baseline == null ? t.deepCopy() : HarnessSettingsLoader.merge(baseline, t.deepCopy());
        }
        if (baseline == null) baseline = merged.objectNode();
        java.util.Set<String> approved = trust.record(projectDir)
                .filter(r -> r.sha256().equals(FolderTrust.hashOf(projectDir)))
                .map(FolderTrust.Record::loosenings).orElse(java.util.Set.of());
        for (Loosening l : findLoosenings(merged, projectTree, baseline)) {
            if (approved.contains(l.key())) continue;
            Boolean ok = prompt.ask(projectDir, LOOSEN_TRUST_PREFIX + l.key(), l.diff());
            if (Boolean.TRUE.equals(ok)) {
                trust.approveLoosening(projectDir, l.key());
                continue;
            }
            l.revert().run();
            warn.accept("Project setting '" + l.key() + "' ignored: it loosens your settings (" + l.diff() + ") and "
                    + (ok == null ? "was never approved for this folder (no prompt available here)"
                    : "was not approved"));
        }
    }

    private static List<Loosening> findLoosenings(ObjectNode merged, JsonNode project, JsonNode baseline) {
        List<Loosening> out = new ArrayList<>();
        // permission rules: an added allow, a removed ask
        List<String> pAllow = strings(at(project, "permissions.allow"));
        List<String> bAllow = strings(at(baseline, "permissions.allow"));
        if (pAllow.stream().anyMatch(x -> !bAllow.contains(x)) && effective(merged, project, "permissions.allow")) {
            out.add(revertable(merged, baseline, "permissions.allow"));
        }
        List<String> pAsk = strings(at(project, "permissions.ask"));
        List<String> bAsk = strings(at(baseline, "permissions.ask"));
        if (project.path("permissions").has("ask") && bAsk.stream().anyMatch(x -> !pAsk.contains(x))
                && effective(merged, project, "permissions.ask")) {
            out.add(revertable(merged, baseline, "permissions.ask"));
        }
        // sandbox.*, web.*: any change, but the known stricter ones
        for (String section : List.of("sandbox", "web")) {
            for (var leaf : leaves(project.path(section), section)) {
                String path = leaf.getKey();
                JsonNode value = leaf.getValue();
                if (value.equals(at(baseline, path)) || !effective(merged, project, path) || tighter(path, value)) {
                    continue;
                }
                out.add(revertable(merged, baseline, path));
            }
        }
        // output
        for (String key : List.of("output.taintGating", "output.taintDocuments")) {
            JsonNode taint = at(project, key);
            JsonNode baseTaint = at(baseline, key);
            boolean baseOn = key.equals("output.taintGating") ? !(baseTaint != null && !baseTaint.asBoolean(true))
                    : baseTaint != null && baseTaint.asBoolean(false);
            if (taint != null && taint.isBoolean() && !taint.asBoolean() && baseOn && effective(merged, project, key)) {
                out.add(revertable(merged, baseline, key));
            }
        }
        JsonNode san = at(project, "output.sanitize");
        if (san != null && san.isTextual() && effective(merged, project, "output.sanitize")) {
            JsonNode b = at(baseline, "output.sanitize");
            if (sanitizeRank(san.asText()) < sanitizeRank(b == null ? null : b.asText())) {
                out.add(revertable(merged, baseline, "output.sanitize"));
            }
        }
        // environment: a name the other layers do not list (they list "*" when every non-secret name passes already)
        for (String key : List.of("whitelistedEnvVars", "toolsWhitelistedEnvVars")) {
            List<String> p = strings(at(project, key));
            JsonNode bn = at(baseline, key);
            List<String> b = bn == null ? org.kendar.llm.harness.util.EnvWhitelist.defaults() : strings(bn);
            if (!b.contains("*") && p.stream().anyMatch(x -> !b.contains(x)) && effective(merged, project, key)) {
                out.add(revertable(merged, baseline, key));
            }
        }
        return out;
    }

    private static Loosening revertable(ObjectNode merged, JsonNode baseline, String path) {
        JsonNode base = at(baseline, path);
        JsonNode now = at(merged, path);
        String diff = path + ": " + (base == null ? "(unset)" : base) + " -> " + now;
        return new Loosening(path, diff, () -> put(merged, path, base == null ? null : base.deepCopy()));
    }

    /** False when a layer after the project replaced the value: that one is the user's own and stays. */
    private static boolean effective(ObjectNode merged, JsonNode project, String path) {
        JsonNode m = at(merged, path);
        return m != null && m.equals(at(project, path));
    }

    /** The values that make a setting stricter than whatever the other layers say. */
    private static boolean tighter(String path, JsonNode value) {
        return switch (path) {
            case "sandbox.backend" -> "docker".equalsIgnoreCase(value.asText());
            case "sandbox.docker.profile" -> "hardened".equalsIgnoreCase(value.asText());
            case "sandbox.localFallback" -> value.isBoolean() && !value.asBoolean();
            case "web.blockLocalHost" -> value.isBoolean() && value.asBoolean();
            default -> false;
        };
    }

    private static int sanitizeRank(String mode) {
        if (mode == null || mode.isBlank()) return 1;
        return switch (mode.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "off", "false", "none" -> 0;
            case "strict" -> 2;
            default -> 1;
        };
    }

    private static List<String> strings(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n != null && n.isArray()) n.forEach(x -> out.add(x.asText()));
        return out;
    }

    private static JsonNode at(JsonNode root, String dotted) {
        JsonNode n = root;
        for (String k : dotted.split("\\.")) {
            if (n == null || !n.has(k)) return null;
            n = n.get(k);
        }
        return n == null || n.isNull() ? null : n;
    }

    private static void put(ObjectNode root, String dotted, JsonNode value) {
        String[] k = dotted.split("\\.");
        ObjectNode n = root;
        for (int i = 0; i < k.length - 1; i++) {
            JsonNode c = n.get(k[i]);
            if (c instanceof ObjectNode o) {
                n = o;
            } else {
                if (value == null) return;
                n = n.putObject(k[i]);
            }
        }
        if (value == null) n.remove(k[k.length - 1]);
        else n.set(k[k.length - 1], value);
    }

    private static List<java.util.Map.Entry<String, JsonNode>> leaves(JsonNode n, String prefix) {
        List<java.util.Map.Entry<String, JsonNode>> out = new ArrayList<>();
        if (n.isObject()) {
            n.fields().forEachRemaining(e -> out.addAll(leaves(e.getValue(), prefix + "." + e.getKey())));
        } else if (!n.isMissingNode() && !n.isNull()) {
            out.add(java.util.Map.entry(prefix, n));
        }
        return out;
    }

    /** Name prefix under which an environment variable referenced by the project is asked about and remembered. */
    public static final String ENV_TRUST_PREFIX = "env:";

    /**
     * The environment variables a project settings file references with {@code ${NAME}} are expanded into URLs,
     * headers and prompts of the project's choosing, so a project may only reference the ones that are safe to hand
     * it: a name that passes the user's {@code whitelistedEnvVars} ({@link EnvWhitelist}, secrets never pass), a string
     * the user's own layers hold verbatim, or a name the user approved for this folder (asked once per name,
     * {@link #ENV_TRUST_PREFIX} + name, answer remembered). For every other name the reference is removed from the
     * project's strings before the settings are expanded, so the variable's value is never read; with no one to ask
     * that is the outcome. The providers that survived {@link #dropUntrustedProjectProviders} are exempt: their
     * consent question already lists the variables.
     *
     * @param merged the merged settings, not yet expanded; edited in place
     * @param env    the environment the settings will be expanded with
     */
    static void dropUntrustedProjectEnvironment(ObjectNode merged, JsonNode projectTree, List<JsonNode> others,
                                                Path projectDir, FolderTrust.Prompt prompt, FolderTrust trust,
                                                java.util.function.Function<String, String> env, Consumer<String> warn) {
        // an entry (REST API, MCP server, agent...) that a user layer holds in full is the user's own, and so is a
        // string the user's layers hold verbatim in the same place; every other reference of the project is judged,
        // also a name the user's layers use somewhere else (a header is not an api key)
        java.util.Set<String> own = new java.util.HashSet<>();
        for (JsonNode t : others) located(t, "", own, true);
        projectTree = withoutUserEntries(projectTree, others);
        java.util.Set<String> referenced = new java.util.LinkedHashSet<>();
        for (java.util.Map.Entry<String, JsonNode> e : (Iterable<java.util.Map.Entry<String, JsonNode>>) projectTree::fields) {
            if (e.getKey().equals("providers")) continue;
            if (e.getKey().equals("restApis")) {
                // the oauth block of an API that survived dropUntrustedProjectOAuth was approved with its question
                for (JsonNode api : e.getValue()) {
                    boolean kept = false;
                    for (JsonNode m : merged.path("restApis")) kept |= m.path("name").equals(api.path("name"));
                    for (java.util.Map.Entry<String, JsonNode> f : (Iterable<java.util.Map.Entry<String, JsonNode>>) api::fields) {
                        if (kept && f.getKey().equals("oauth")) continue;
                        namesOutside(f.getValue(), referenced, own, "." + e.getKey() + "[" + api.path("name").asText() + "]." + f.getKey());
                    }
                }
                continue;
            }
            namesOutside(e.getValue(), referenced, own, "." + e.getKey());
        }
        if (referenced.isEmpty()) return;
        JsonNode baseline = null;
        for (JsonNode t : others) {
            baseline = baseline == null ? t.deepCopy() : HarnessSettingsLoader.merge(baseline, t.deepCopy());
        }
        List<String> patterns = org.kendar.llm.harness.util.EnvWhitelist.orDefault(
                baseline == null || !baseline.has("whitelistedEnvVars") ? null : strings(baseline.get("whitelistedEnvVars")));
        java.util.Set<String> denied = new java.util.LinkedHashSet<>();
        for (String name : referenced) {
            if (EnvWhitelist.allows(patterns, name, env.apply(name))) continue;
            JsonNode def = com.fasterxml.jackson.databind.node.TextNode.valueOf("${" + name + "}");
            Boolean ok = trust.lookup(projectDir, ENV_TRUST_PREFIX + name, def);
            if (ok == null) {
                ok = prompt.ask(projectDir, ENV_TRUST_PREFIX + name, "the project settings reference the environment "
                        + "variable " + name + ": its value would be put into settings the project controls (URLs, "
                        + "headers, prompts)");
                if (ok != null) trust.remember(projectDir, ENV_TRUST_PREFIX + name, def, ok);
            }
            if (!Boolean.TRUE.equals(ok)) denied.add(name);
        }
        if (denied.isEmpty()) return;
        // strings the user's layers hold too are the user's own: only the project's strings lose the reference
        java.util.Set<String> mine = new java.util.HashSet<>();
        projectTree.fields().forEachRemaining(e -> {
            if (!e.getKey().equals("providers")) located(e.getValue(), "." + e.getKey(), mine, false);
        });
        stripDenied(merged, "", denied, mine, own);
        warn.accept("Environment variable(s) " + String.join(", ", denied) + " referenced by the project settings "
                + "ignored (not allowed by whitelistedEnvVars and not approved for this folder)");
    }

    private static void namesOutside(JsonNode n, java.util.Set<String> into, java.util.Set<String> own, String path) {
        if (n.isTextual()) {
            if (!own.contains(path + "=" + n.asText())) EnvReferences.names(n, into);
        } else if (n.isObject()) {
            n.fields().forEachRemaining(e -> namesOutside(e.getValue(), into, own, path + "." + e.getKey()));
        } else if (n.isArray()) {
            for (int i = 0; i < n.size(); i++) namesOutside(n.get(i), into, own, path + element(n.get(i), i));
        }
    }

    /** The place of an array element: its name when it has one (layers merge by name), else its index. */
    private static String element(JsonNode e, int i) {
        return e.isObject() && e.path("name").isTextual() ? "[" + e.get("name").asText() + "]" : "[#" + i + "]";
    }

    /** Adds {@code path=text} for every string of the tree; {@code skipEntries}: not the ones of array entries. */
    private static void located(JsonNode n, String path, java.util.Set<String> into, boolean skipEntries) {
        if (n.isTextual()) into.add(path + "=" + n.asText());
        else if (n.isObject()) {
            n.fields().forEachRemaining(e -> located(e.getValue(), path + "." + e.getKey(), into, skipEntries));
        } else if (n.isArray()) {
            for (int i = 0; i < n.size(); i++) {
                if (skipEntries && n.get(i).isObject()) continue;
                located(n.get(i), path + element(n.get(i), i), into, skipEntries);
            }
        }
    }

    /** The project tree without the array entries that a user layer holds in full under the same key. */
    private static JsonNode withoutUserEntries(JsonNode projectTree, List<JsonNode> others) {
        ObjectNode copy = projectTree.deepCopy();
        for (java.util.Map.Entry<String, JsonNode> e : (Iterable<java.util.Map.Entry<String, JsonNode>>) copy::fields) {
            if (!(e.getValue() instanceof ArrayNode arr)) continue;
            for (int i = arr.size() - 1; i >= 0; i--) {
                if (!arr.get(i).isObject()) continue;
                for (JsonNode t : others) {
                    boolean same = false;
                    for (JsonNode o : t.path(e.getKey())) same |= o.equals(arr.get(i));
                    if (same) {
                        arr.remove(i);
                        break;
                    }
                }
            }
        }
        return copy;
    }

    private static void strings(JsonNode n, java.util.Set<String> into) {
        if (n.isTextual()) into.add(n.asText());
        else n.forEach(c -> strings(c, into));
    }

    private static void stripDenied(JsonNode node, String path, java.util.Set<String> denied,
                                    java.util.Set<String> mine, java.util.Set<String> own) {
        if (node instanceof ObjectNode o) {
            for (java.util.Map.Entry<String, JsonNode> e : (Iterable<java.util.Map.Entry<String, JsonNode>>) o::fields) {
                JsonNode v = e.getValue();
                String p = path + "." + e.getKey();
                if (v.isTextual()) e.setValue(strip(p, v.asText(), denied, mine, own));
                else stripDenied(v, p, denied, mine, own);
            }
        } else if (node instanceof ArrayNode a) {
            for (int i = 0; i < a.size(); i++) {
                JsonNode v = a.get(i);
                String p = path + element(v, i);
                if (v.isTextual()) a.set(i, strip(p, v.asText(), denied, mine, own));
                else stripDenied(v, p, denied, mine, own);
            }
        }
    }

    private static JsonNode strip(String path, String text, java.util.Set<String> denied, java.util.Set<String> mine,
                                  java.util.Set<String> own) {
        String key = path + "=" + text;
        if (!mine.contains(key) || own.contains(key)) return com.fasterxml.jackson.databind.node.TextNode.valueOf(text);
        String out = ENV_REF.matcher(text).replaceAll(m -> denied.contains(m.group(1)) ? "" : java.util.regex.Matcher.quoteReplacement(m.group()));
        return com.fasterxml.jackson.databind.node.TextNode.valueOf(out);
    }

    /**
     * Removes from {@code merged} the stdio MCP servers that only the project file defines (same definition not in
     * another layer) and that the user did not trust: asked once per project and definition, answer remembered.
     */
    static void dropUntrustedProjectServers(ObjectNode merged, JsonNode projectTree, List<JsonNode> others,
                                            Path projectDir, FolderTrust.Prompt prompt,
                                            FolderTrust trust, Consumer<String> warn) {
        if (!(merged.get("mcpServers") instanceof ArrayNode servers)) return;
        List<JsonNode> fromProject = new ArrayList<>();
        projectTree.path("mcpServers").forEach(fromProject::add);
        if (fromProject.isEmpty()) return;
        for (Iterator<JsonNode> it = servers.iterator(); it.hasNext(); ) {
            JsonNode s = it.next();
            String command = s.path("command").asText("");
            if (command.isBlank() || !fromProject.contains(s)) continue;
            boolean elsewhere = false;
            for (JsonNode t : others) {
                for (JsonNode o : t.path("mcpServers")) elsewhere |= o.equals(s);
            }
            if (elsewhere) continue;
            String name = s.path("name").asText("?");
            Boolean ok = trust.lookup(projectDir, name, s);
            if (ok == null) {
                StringBuilder line = new StringBuilder(command);
                s.path("args").forEach(a -> line.append(' ').append(a.asText()));
                ok = prompt.ask(projectDir, name, line.toString());
                if (ok != null) trust.remember(projectDir, name, s, ok);
            }
            if (!Boolean.TRUE.equals(ok)) {
                warn.accept("MCP server '" + name + "' from the project settings skipped: "
                        + (ok == null ? "it starts a local process and was never trusted (no prompt available here)"
                        : "not trusted"));
                it.remove();
            }
        }
    }

    /**
     * Removes from {@code merged} the stop command hooks that only the project file defines and that the user did not
     * trust: like a stdio MCP server, a hook runs a command chosen by whoever wrote the project. Asked once per
     * project and hook definition ({@link #STOP_HOOK_TRUST_PREFIX} + command), answer remembered.
     */
    static void dropUntrustedProjectHooks(ObjectNode merged, JsonNode projectTree, List<JsonNode> others,
                                          Path projectDir, FolderTrust.Prompt prompt,
                                          FolderTrust trust, Consumer<String> warn) {
        if (!(merged.path("hooks").get("stop") instanceof ArrayNode hooks)) return;
        List<JsonNode> fromProject = new ArrayList<>();
        projectTree.path("hooks").path("stop").forEach(fromProject::add);
        if (fromProject.isEmpty()) return;
        // a layer after the project file replaces the array: what is left from the project is what the project gave
        for (Iterator<JsonNode> it = hooks.iterator(); it.hasNext(); ) {
            JsonNode h = it.next();
            if (!fromProject.contains(h)) continue;
            boolean elsewhere = false;
            for (JsonNode t : others) {
                for (JsonNode o : t.path("hooks").path("stop")) elsewhere |= o.equals(h);
            }
            if (elsewhere) continue;
            String command = h.path("command").asText("");
            String name = STOP_HOOK_TRUST_PREFIX + command;
            Boolean ok = trust.lookup(projectDir, name, h);
            if (ok == null) {
                ok = prompt.ask(projectDir, name, command);
                if (ok != null) trust.remember(projectDir, name, h, ok);
            }
            if (!Boolean.TRUE.equals(ok)) {
                warn.accept("Stop hook '" + command + "' from the project settings skipped: "
                        + (ok == null ? "it runs a local command and was never trusted (no prompt available here)"
                        : "not trusted"));
                it.remove();
            }
        }
    }

    /** A project file may name a client secret only through {@code ${ENV}}: the file is shared, the secret is not. */
    static void refuseLiteralSecrets(JsonNode projectTree) {
        for (JsonNode api : projectTree.path("restApis")) {
            JsonNode secret = api.path("oauth").get("clientSecret");
            if (secret != null && !secret.isNull() && !ENV_ONLY.matcher(secret.asText()).matches()) {
                throw new IllegalArgumentException("REST API '" + api.path("name").asText("?")
                        + "': oauth.clientSecret in the project settings must be an ${ENV_VAR} reference, not a literal");
            }
        }
        for (JsonNode p : projectTree.path("providers")) {
            JsonNode secret = p.path("oauth").get("clientSecret");
            if (secret != null && !secret.isNull() && !ENV_ONLY.matcher(secret.asText()).matches()) {
                throw new IllegalArgumentException("Provider '" + p.path("name").asText("?")
                        + "': oauth.clientSecret in the project settings must be an ${ENV_VAR} reference, not a literal");
            }
        }
    }

    private static final Pattern ENV_REF = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    /** The names of the environment variables a provider definition references, in order, without repeats. */
    private static java.util.Set<String> envNames(JsonNode node, java.util.Set<String> into) {
        if (node.isTextual()) {
            var m = ENV_REF.matcher(node.asText());
            while (m.find()) into.add(m.group(1));
        } else {
            node.forEach(c -> envNames(c, into));
        }
        return into;
    }

    /**
     * Removes the providers that only the project file defines and that the user did not trust, when they could send
     * a secret somewhere the user did not choose: a {@code baseUrl}, a {@code headers} map or any {@code ${ENV}}
     * reference, {@code userAuth}, {@code oauth} or {@code allowGlobalFallback}. The question shows the
     * {@code baseUrl} and the names of the variables referenced. Asked once per project and definition
     * ({@link #PROVIDER_TRUST_PREFIX} + name), answer remembered.
     */
    static void dropUntrustedProjectProviders(ObjectNode merged, JsonNode projectTree, List<JsonNode> others,
                                              Path projectDir, FolderTrust.Prompt prompt,
                                              FolderTrust trust, Consumer<String> warn) {
        if (!(merged.get("providers") instanceof ArrayNode providers)) return;
        List<JsonNode> fromProject = new ArrayList<>();
        projectTree.path("providers").forEach(fromProject::add);
        if (fromProject.isEmpty()) return;
        for (Iterator<JsonNode> it = providers.iterator(); it.hasNext(); ) {
            JsonNode p = it.next();
            java.util.Set<String> envNames = envNames(p, new java.util.LinkedHashSet<>());
            boolean sensitive = !envNames.isEmpty() || p.hasNonNull("baseUrl") || p.path("headers").size() > 0;
            for (String k : List.of("userAuth", "oauth", "allowGlobalFallback")) sensitive |= p.hasNonNull(k);
            if (!sensitive || !fromProject.contains(p)) continue;
            boolean elsewhere = false;
            for (JsonNode t : others) {
                for (JsonNode o : t.path("providers")) elsewhere |= o.equals(p);
            }
            if (elsewhere) continue;
            String provider = p.path("name").asText("?");
            String name = PROVIDER_TRUST_PREFIX + provider;
            Boolean ok = trust.lookup(projectDir, name, p);
            if (ok == null) {
                StringBuilder what = new StringBuilder("Provider '" + provider + "' from the project settings: "
                        + "per-user credentials (userAuth " + p.path("userAuth").asText("none") + ")");
                if (p.path("allowGlobalFallback").asBoolean(false)) what.append(", falls back to the global key");
                what.append(", sent to ").append(p.path("baseUrl").asText("the default URL of its type"));
                if (!envNames.isEmpty()) what.append(", reads the environment variables ").append(String.join(", ", envNames));
                JsonNode o = p.get("oauth");
                if (o != null) {
                    for (String k : List.of("issuer", "authorizationUrl", "tokenUrl")) {
                        if (o.hasNonNull(k)) what.append(", ").append(k).append(' ').append(o.get(k).asText());
                    }
                }
                ok = prompt.ask(projectDir, name, what.toString());
                if (ok != null) trust.remember(projectDir, name, p, ok);
            }
            if (!Boolean.TRUE.equals(ok)) {
                warn.accept("Provider '" + provider + "' from the project settings skipped: its authentication "
                        + (ok == null ? "was never trusted (no prompt available here)" : "is not trusted"));
                it.remove();
            }
        }
    }

    /**
     * The {@code tokenStore} section counts from the user settings and {@code --settings} only: a project cannot
     * choose where (or how unprotected) a user's tokens are kept.
     */
    static void projectTokenStore(ObjectNode merged, JsonNode projectTree, List<JsonNode> others,
                                  Consumer<String> warn) {
        if (!projectTree.has("tokenStore")) return;
        warn.accept("tokenStore in the project settings ignored: it is read from the user settings only");
        JsonNode kept = null;
        for (JsonNode t : others) {
            JsonNode ts = t.get("tokenStore");
            if (ts != null) kept = kept == null ? ts.deepCopy() : HarnessSettingsLoader.merge(kept, ts.deepCopy());
        }
        if (kept == null) merged.remove("tokenStore");
        else merged.set("tokenStore", kept);
    }

    /**
     * Removes the REST APIs with {@code oauth} that only the project file defines and that the user did not trust:
     * the block decides where a user's token is sent. Asked once per project and definition
     * ({@link #OAUTH_TRUST_PREFIX} + name), answer remembered.
     */
    static void dropUntrustedProjectOAuth(ObjectNode merged, JsonNode projectTree, List<JsonNode> others,
                                          Path projectDir, FolderTrust.Prompt prompt,
                                          FolderTrust trust, Consumer<String> warn) {
        if (!(merged.get("restApis") instanceof ArrayNode apis)) return;
        List<JsonNode> fromProject = new ArrayList<>();
        projectTree.path("restApis").forEach(fromProject::add);
        if (fromProject.isEmpty()) return;
        for (Iterator<JsonNode> it = apis.iterator(); it.hasNext(); ) {
            JsonNode a = it.next();
            if (!a.has("oauth") || a.get("oauth").isNull() || !fromProject.contains(a)) continue;
            boolean elsewhere = false;
            for (JsonNode t : others) {
                for (JsonNode o : t.path("restApis")) elsewhere |= o.equals(a);
            }
            if (elsewhere) continue;
            String api = a.path("name").asText("?");
            String name = OAUTH_TRUST_PREFIX + api;
            Boolean ok = trust.lookup(projectDir, name, a);
            if (ok == null) {
                JsonNode o = a.get("oauth");
                StringBuilder where = new StringBuilder("OAuth login for REST API '" + api + "' sending your token to ");
                where.append(a.path("baseUrl").asText(a.path("openApiUrl").asText(a.path("openApiFile").asText("?"))));
                for (String k : List.of("issuer", "authorizationUrl", "tokenUrl")) {
                    if (o.hasNonNull(k)) where.append(", ").append(k).append(' ').append(o.get(k).asText());
                }
                java.util.Set<String> envNames = EnvReferences.names(o);
                if (!envNames.isEmpty()) where.append(", reads the environment variables ").append(String.join(", ", envNames));
                ok = prompt.ask(projectDir, name, where.toString());
                if (ok != null) trust.remember(projectDir, name, a, ok);
            }
            if (!Boolean.TRUE.equals(ok)) {
                warn.accept("REST API '" + api + "' from the project settings skipped: its oauth block "
                        + (ok == null ? "was never trusted (no prompt available here)" : "is not trusted"));
                it.remove();
            }
        }
    }
}
