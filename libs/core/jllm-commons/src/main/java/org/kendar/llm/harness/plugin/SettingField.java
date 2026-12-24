package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One setting of a plugin. The host draws the input, checks the value and stores it; the plugin only reads it. Build
 * one with {@link #of} and the {@code with...} methods.
 *
 * @param key          the key under {@code plugins.<id>.settings}
 * @param type         what the value is
 * @param label        the name shown
 * @param help         an explanation shown with the field; may be null
 * @param defaultValue the value when nothing is set; null = none
 * @param options      the values of an {@link Type#ENUM}; empty for the other types
 * @param min          the smallest value of a number, or of a size in bytes; null = no limit
 * @param max          the largest one; null = no limit
 * @param levels       where it can be set; {@link Level#GLOBAL} when null or empty. A limit or a permission must not
 *                     name {@link Level#USER}: users would raise their own limits
 * @param restart      the plugin reads the value in {@code install}: a change applies after a restart. False: the plugin
 *                     asks {@link PluginSettings} at each call
 */
public record SettingField(String key, Type type, String label, String help, JsonNode defaultValue,
                           List<String> options, Double min, Double max, Set<Level> levels, boolean restart) {

    /** What a value is, in JSON. */
    public enum Type {
        STRING,
        /** A whole number. */
        INT,
        NUMBER,
        BOOL,
        /** Text, one of the options. */
        ENUM,
        /** A number of bytes, or text with a unit: {@code 256MB}. */
        SIZE,
        STRING_LIST,
        /** An object whose values are text. */
        STRING_MAP,
        /** {@code env:NAME}: the name of an environment variable of the server, never the secret. */
        SECRET_REF
    }

    /** Who sets a value: the most specific one wins. */
    public enum Level {
        /** An administrator, for everybody. */
        GLOBAL,
        /** An administrator, for the users of a role. */
        ROLE,
        /** The user, for themselves. */
        USER
    }

    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Pattern ENV_REF = Pattern.compile("env:[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern SIZE = Pattern.compile("(\\d{1,18})\\s*(B|KB|MB|GB)?");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public SettingField {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid setting key '" + key + "'");
        }
        if (type == null) throw new IllegalArgumentException("Setting '" + key + "' has no type");
        label = label == null || label.isBlank() ? key : label;
        options = options == null ? List.of() : List.copyOf(options);
        levels = levels == null || levels.isEmpty() ? Set.of(Level.GLOBAL) : Set.copyOf(levels);
        if ((type == Type.ENUM) == options.isEmpty()) {
            throw new IllegalArgumentException("Setting '" + key + "': an ENUM, and nothing else, has options");
        }
        if (type == Type.SECRET_REF && !levels.equals(Set.of(Level.GLOBAL))) {
            throw new IllegalArgumentException("Setting '" + key + "': a secret reference is global only (the secret of "
                    + "a user is a connection)");
        }
        if (restart && !levels.equals(Set.of(Level.GLOBAL))) {
            throw new IllegalArgumentException("Setting '" + key + "': only a global setting can need a restart");
        }
        if (defaultValue != null && defaultValue.isNull()) defaultValue = null;
        if (defaultValue != null) check(key, type, options, min, max, defaultValue);
    }

    /** A global field read at each call, without default. */
    public static SettingField of(String key, Type type, String label) {
        return new SettingField(key, type, label, null, null, null, null, null, null, false);
    }

    /** An {@link Type#ENUM}. */
    public static SettingField oneOf(String key, String label, String... options) {
        return new SettingField(key, Type.ENUM, label, null, null, List.of(options), null, null, null, false);
    }

    public SettingField withHelp(String help) {
        return new SettingField(key, type, label, help, defaultValue, options, min, max, levels, restart);
    }

    /** @param value any value Jackson writes as JSON: text, a number, a boolean, a list or a map */
    public SettingField withDefault(Object value) {
        return new SettingField(key, type, label, help, MAPPER.valueToTree(value), options, min, max, levels, restart);
    }

    public SettingField withRange(Number min, Number max) {
        return new SettingField(key, type, label, help, defaultValue, options, min == null ? null : min.doubleValue(),
                max == null ? null : max.doubleValue(), levels, restart);
    }

    public SettingField withLevels(Level first, Level... more) {
        return new SettingField(key, type, label, help, defaultValue, options, min, max, EnumSet.of(first, more), restart);
    }

    public SettingField needsRestart() {
        return new SettingField(key, type, label, help, defaultValue, options, min, max, levels, true);
    }

    /**
     * Checks a value to store.
     *
     * @throws IllegalArgumentException with the message to show; it never repeats the value of a secret reference
     */
    public void check(JsonNode value) {
        check(key, type, options, min, max, value);
    }

    private static void check(String key, Type type, List<String> options, Double min, Double max, JsonNode v) {
        if (v == null || v.isNull() || v.isMissingNode()) throw bad(key, "needs a value");
        switch (type) {
            case STRING -> require(v.isTextual(), key, "must be text");
            case INT -> {
                require(v.isIntegralNumber() && v.canConvertToLong(), key, "must be a whole number");
                range(key, min, max, v.asDouble());
            }
            case NUMBER -> {
                require(v.isNumber() && Double.isFinite(v.asDouble()), key, "must be a number");
                range(key, min, max, v.asDouble());
            }
            case BOOL -> require(v.isBoolean(), key, "must be true or false");
            case ENUM -> require(v.isTextual() && options.contains(v.asText()), key, "must be one of " + options);
            case SIZE -> range(key, min, max, bytes(key, v));
            case STRING_LIST -> {
                require(v.isArray(), key, "must be a list of texts");
                v.forEach(e -> require(e.isTextual(), key, "must be a list of texts"));
            }
            case STRING_MAP -> {
                require(v.isObject(), key, "must be an object of texts");
                v.forEach(e -> require(e.isTextual(), key, "must be an object of texts"));
            }
            case SECRET_REF -> require(v.isTextual() && ENV_REF.matcher(v.asText()).matches(), key,
                    "must be an env:NAME reference to an environment variable of the server, never the secret itself");
        }
    }

    private static double bytes(String key, JsonNode v) {
        if (v.isIntegralNumber() && v.canConvertToLong() && v.asLong() > 0) return v.asLong();
        if (v.isTextual()) {
            Matcher m = SIZE.matcher(v.asText().strip().toUpperCase(Locale.ROOT));
            if (m.matches()) {
                long unit = switch (m.group(2) == null ? "B" : m.group(2)) {
                    case "KB" -> 1L << 10;
                    case "MB" -> 1L << 20;
                    case "GB" -> 1L << 30;
                    default -> 1;
                };
                long amount = Long.parseLong(m.group(1));
                if (amount > 0 && amount <= Long.MAX_VALUE / unit) return amount * unit;
            }
        }
        throw bad(key, "must be a positive number of bytes or a size such as 256MB");
    }

    private static void range(String key, Double min, Double max, double v) {
        if (min != null && v < min) throw bad(key, "must be at least " + plain(min));
        if (max != null && v > max) throw bad(key, "must be at most " + plain(max));
    }

    private static String plain(double d) {
        return java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    private static void require(boolean ok, String key, String what) {
        if (!ok) throw bad(key, what);
    }

    private static IllegalArgumentException bad(String key, String what) {
        return new IllegalArgumentException("Setting '" + key + "' " + what);
    }
}
