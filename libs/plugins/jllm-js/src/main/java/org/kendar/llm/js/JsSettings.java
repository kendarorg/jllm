package org.kendar.llm.js;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.kendar.llm.harness.plugin.SettingField.Level;
import org.kendar.llm.harness.plugin.SettingField.Type;
import org.kendar.llm.harness.plugin.SettingField;

/**
 * {@code plugins.js.settings}.
 *
 * @param statementLimit     statements a script may execute (constrained profile; the isolate relies on the CPU limit)
 * @param maxTimeoutSeconds  ceiling of the per-call {@code timeoutSeconds}; the clock stands still during tool calls
 * @param gracefulSeconds    time a script gets after the user stopped the run before it is killed
 * @param fileJail           file tools called by a script work in the chat's scratch directory only
 * @param maxWallSeconds     total time of a script, tool calls included; never paused
 * @param maxInnerCalls      tool calls one script may make
 * @param maxConcurrentRuns  scripts running at once; zero is unlimited
 * @param engine             which profile runs the scripts
 * @param policy             sandbox policy of the isolated profile
 * @param maxHeapMemory      bytes of script heap (isolated profile, or constrained where the runtime counts it)
 * @param maxIsolateMemory   bytes of the whole isolate
 * @param maxStackFrames     script call depth
 * @param maxAstDepth        nesting depth of the parsed script
 * @param maxRunAllocatedBytes allocation budget of one run (memory watchdog of the constrained profile)
 * @param heapKillRatio      share of the JVM's old generation, after a collection, above which the watchdog kills the
 *                           biggest allocating run
 * @param strategy           which script engine runs a script: {@code in-process} (the default: the engine of
 *                           {@code engine}), {@code isolated}, {@code constrained}, or the id an installed plugin
 *                           contributes, e.g. {@code container}. Can be set per role. A strategy nobody contributes
 *                           fails the run closed, it never falls back to in-process
 * @param inProcessAllowed   administrator switch: false forbids every in-process strategy (in-process, isolated,
 *                           constrained) even when GraalJS is installed, for a container-only operator; selecting one
 *                           then fails the run closed. Default true
 */
public record JsSettings(long statementLimit, int maxTimeoutSeconds, int gracefulSeconds, boolean fileJail,
                         int maxWallSeconds, int maxInnerCalls, int maxConcurrentRuns, EngineChoice engine, Policy policy,
                         long maxHeapMemory, long maxIsolateMemory, int maxStackFrames, int maxAstDepth,
                         long maxRunAllocatedBytes, double heapKillRatio, String strategy,
                         boolean inProcessAllowed) {

    /** The strategy that means: the in-process engine the {@code engine} setting names. */
    public static final String IN_PROCESS = "in-process";

    public JsSettings {
        strategy = strategy == null ? IN_PROCESS : strategy;
    }

    /** The same settings with another in-process engine. */
    public JsSettings withEngine(EngineChoice engine) {
        return new JsSettings(statementLimit, maxTimeoutSeconds, gracefulSeconds, fileJail, maxWallSeconds,
                maxInnerCalls, maxConcurrentRuns, engine, policy, maxHeapMemory, maxIsolateMemory, maxStackFrames,
                maxAstDepth, maxRunAllocatedBytes, heapKillRatio, strategy, inProcessAllowed);
    }

    /** The {@code engine} setting. */
    public enum EngineChoice {
        /**
         * Explicit opt-in, trusted single-user setups only: GraalJS in the JVM's heap with the CONSTRAINED policy. It is
         * not a security boundary against hostile scripts (the isolate is), and it is never picked automatically.
         */
        CONSTRAINED,
        /** The default: the isolate. Disables the tool, with a reason, when there is none: fail closed, no downgrade. */
        ISOLATED
    }

    /** The {@code policy} setting: the sandbox policy of the isolated profile. */
    public enum Policy {
        ISOLATED,
        /** The strictest policy; the default of the web application. */
        UNTRUSTED
    }

    private static final String PREFIX = "plugins.js.settings.";
    private static final long MIB = 1024L * 1024L;

    public static JsSettings defaults() {
        return new JsSettings(1_000_000L, 120, 10, true, 300, 200, 4, EngineChoice.ISOLATED, Policy.ISOLATED,
                256 * MIB, 1024 * MIB, 2000, 1000, 1024 * MIB, 0.85, IN_PROCESS, true);
    }

    /**
     * The fields the host shows. Those that need a restart configure an engine, which is opened once; the others are read
     * for each run and reach every engine through {@link ScriptRequest#limits()}.
     */
    static List<SettingField> fields() {
        JsSettings d = defaults();
        return List.of(
                SettingField.of("strategy", Type.STRING, "Script strategy")
                        .withHelp("in-process (the engine below), isolated, constrained, or the id of an installed plugin's "
                                + "engine such as container. A strategy that cannot run is an error, never another one")
                        .withDefault(d.strategy()).withLevels(Level.GLOBAL, Level.ROLE),
                SettingField.oneOf("engine", "Engine", names(EngineChoice.values()))
                        .withHelp("isolated: a native isolate with its own memory. constrained: shares the memory of the "
                                + "server and is no security boundary, for trusted single-user setups only")
                        .withDefault(name(d.engine())).needsRestart(),
                SettingField.oneOf("policy", "Sandbox policy", names(Policy.values()))
                        .withHelp("Of the isolated engine; untrusted is the strictest")
                        .withDefault(name(d.policy())).needsRestart(),
                SettingField.of("inProcessAllowed", Type.BOOL, "Allow the in-process engines")
                        .withHelp("Off: scripts run only with the engine of another plugin, such as container")
                        .withDefault(d.inProcessAllowed()).needsRestart(),
                count("maxTimeoutSeconds", "Longest script time (seconds)", d.maxTimeoutSeconds())
                        .withHelp("Highest timeout a call may ask for; the time of tool calls does not count"),
                count("maxWallSeconds", "Longest total time (seconds)", d.maxWallSeconds())
                        .withHelp("Tool calls and approvals included"),
                count("gracefulSeconds", "Time to clean up (seconds)", d.gracefulSeconds())
                        .withHelp("What a script gets after the user stopped the run, before it is killed"),
                count("maxInnerCalls", "Tool calls per script", d.maxInnerCalls()),
                count("maxConcurrentRuns", "Scripts at once", d.maxConcurrentRuns()).withRange(0, Integer.MAX_VALUE)
                        .withHelp("For each engine; 0: no limit").needsRestart(),
                SettingField.of("fileJail", Type.BOOL, "Keep files in the script directory")
                        .withHelp("The file tools called by a script work in the chat's scratch directory only")
                        .withDefault(d.fileJail()),
                SettingField.of("statementLimit", Type.INT, "Statements per script")
                        .withHelp("Not counted by the isolated engine, which stops at its CPU time limit")
                        .withDefault(d.statementLimit()).withRange(1, null),
                count("maxStackFrames", "Call depth", d.maxStackFrames()),
                count("maxAstDepth", "Nesting depth of the code", d.maxAstDepth())
                        .needsRestart(), // the contexts of one engine must all have the same
                SettingField.of("maxHeapMemory", Type.SIZE, "Script memory")
                        .withHelp("For example 256MB").withDefault(Sizes.megabytes(d.maxHeapMemory())).needsRestart(),
                SettingField.of("maxIsolateMemory", Type.SIZE, "Isolate memory")
                        .withHelp("The whole isolated engine, shared by the scripts that run at once")
                        .withDefault(Sizes.megabytes(d.maxIsolateMemory())).needsRestart(),
                SettingField.of("maxRunAllocatedBytes", Type.SIZE, "Memory a script may allocate")
                        .withHelp("Constrained engine, where the runtime does not count script memory")
                        .withDefault(Sizes.megabytes(d.maxRunAllocatedBytes())),
                SettingField.of("heapKillRatio", Type.NUMBER, "Server memory that stops a script")
                        .withHelp("Constrained engine: share of the server's memory, above 0 and up to 1, at which the "
                                + "script that allocated the most is stopped")
                        .withDefault(d.heapKillRatio()).withRange(0, 1).needsRestart());
    }

    private static SettingField count(String key, String label, int d) {
        return SettingField.of(key, Type.INT, label).withDefault(d).withRange(1, Integer.MAX_VALUE);
    }

    private static String name(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }

    private static String[] names(Enum<?>[] values) {
        return Arrays.stream(values).map(JsSettings::name).toArray(String[]::new);
    }

    /**
     * @throws IllegalArgumentException naming the key, for an unknown enum value, a non-positive number or a value of
     *                                  the wrong type
     */
    public static JsSettings from(JsonNode n) {
        JsSettings d = defaults();
        if (n == null || !n.isObject()) return d;
        return new JsSettings(
                positiveLong(n, "statementLimit", d.statementLimit()),
                positiveInt(n, "maxTimeoutSeconds", d.maxTimeoutSeconds()),
                positiveInt(n, "gracefulSeconds", d.gracefulSeconds()),
                bool(n, "fileJail", d.fileJail()),
                positiveInt(n, "maxWallSeconds", d.maxWallSeconds()),
                positiveInt(n, "maxInnerCalls", d.maxInnerCalls()),
                nonNegativeInt(n, "maxConcurrentRuns", d.maxConcurrentRuns()),
                enumValue(n, "engine", EngineChoice.class, d.engine()),
                enumValue(n, "policy", Policy.class, d.policy()),
                size(n, "maxHeapMemory", d.maxHeapMemory()),
                size(n, "maxIsolateMemory", d.maxIsolateMemory()),
                positiveInt(n, "maxStackFrames", d.maxStackFrames()),
                positiveInt(n, "maxAstDepth", d.maxAstDepth()),
                size(n, "maxRunAllocatedBytes", d.maxRunAllocatedBytes()),
                ratio(n, "heapKillRatio", d.heapKillRatio()),
                strategyId(n, "strategy", d.strategy()),
                bool(n, "inProcessAllowed", d.inProcessAllowed()));
    }

    private static String strategyId(JsonNode n, String key, String d) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return d;
        String s = v.isTextual() ? v.asText().strip().toLowerCase(Locale.ROOT) : "";
        if (!s.matches("[a-z][a-z0-9-]*")) {
            throw bad(key, "expected a strategy id such as in-process, isolated, constrained or container, got " + v);
        }
        return s;
    }

    private static IllegalArgumentException bad(String key, String what) {
        return new IllegalArgumentException("Invalid setting " + PREFIX + key + ": " + what);
    }

    private static boolean bool(JsonNode n, String key, boolean d) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return d;
        if (!v.isBoolean()) throw bad(key, "expected true or false, got " + v);
        return v.asBoolean();
    }

    private static long positiveLong(JsonNode n, String key, long d) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return d;
        if (!v.isIntegralNumber()) throw bad(key, "expected a whole number, got " + v);
        if (v.asLong() <= 0) throw bad(key, "must be greater than zero, got " + v);
        return v.asLong();
    }

    private static int positiveInt(JsonNode n, String key, int d) {
        long v = positiveLong(n, key, d);
        if (v > Integer.MAX_VALUE) throw bad(key, "too large: " + v);
        return (int) v;
    }

    private static int nonNegativeInt(JsonNode n, String key, int d) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return d;
        if (!v.isIntegralNumber()) throw bad(key, "expected a whole number, got " + v);
        if (v.asLong() < 0 || v.asLong() > Integer.MAX_VALUE) throw bad(key, "must be zero or more, got " + v);
        return v.asInt();
    }

    private static double ratio(JsonNode n, String key, double d) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return d;
        if (!v.isNumber()) throw bad(key, "expected a number, got " + v);
        double r = v.asDouble();
        if (!(r > 0 && r <= 1)) throw bad(key, "must be above 0 and at most 1, got " + v);
        return r;
    }

    private static <E extends Enum<E>> E enumValue(JsonNode n, String key, Class<E> type, E d) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return d;
        String s = v.isTextual() ? v.asText().strip().toUpperCase(Locale.ROOT) : "";
        for (E e : type.getEnumConstants()) if (e.name().equals(s)) return e;
        throw bad(key, "expected one of " + Arrays.stream(type.getEnumConstants())
                .map(JsSettings::name).toList() + ", got " + v);
    }

    /** A number of bytes, or text with a unit: {@code 256MB}, {@code 1GB}, {@code 512KB}. */
    private static long size(JsonNode n, String key, long d) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return d;
        if (v.isIntegralNumber()) {
            if (v.asLong() <= 0) throw bad(key, "must be greater than zero, got " + v);
            return v.asLong();
        }
        if (v.isTextual()) {
            String s = v.asText().strip().toUpperCase(Locale.ROOT);
            long unit = 1;
            String digits = s;
            for (String[] u : new String[][]{{"KB", "1024"}, {"MB", "1048576"}, {"GB", "1073741824"}, {"B", "1"}}) {
                if (s.endsWith(u[0])) {
                    unit = Long.parseLong(u[1]);
                    digits = s.substring(0, s.length() - u[0].length()).strip();
                    break;
                }
            }
            try {
                long amount = Long.parseLong(digits);
                if (amount > 0 && amount <= Long.MAX_VALUE / unit) return amount * unit;
            } catch (NumberFormatException ignored) {
                // falls through to the error
            }
        }
        throw bad(key, "expected a positive number of bytes or a size such as 256MB, got " + v);
    }
}
