package org.kendar.llm.evalrunner.bench;

import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.Workspace;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Checks the form values of a bench and builds the options of the fields that have a flag. Every value is checked:
 * the arguments go to the commands without a shell, and a value is never read as an option.
 */
public final class CommandBuilder {

    private static final int MAX_VALUE = 500;
    private static final Pattern INTEGER = Pattern.compile("\\d{1,9}");
    private static final Pattern DECIMAL = Pattern.compile("\\d{1,9}(\\.\\d{1,6})?");
    private static final Pattern LIST_SEPARATOR = Pattern.compile("[\\s,]+");
    /** Characters a Windows {@code .cmd} (mvn.cmd) would read as shell syntax, and quotes. */
    private static final String FORBIDDEN = "\"`&|<>^%";

    private CommandBuilder() {
    }

    /**
     * @param args      the options of the fields with a flag
     * @param values    the checked values, defaults applied, of every field
     * @param resume    a run to resume is chosen
     * @param resumeDir the folder of that run, else null
     */
    public record Command(List<String> args, Map<String, String> values, boolean resume, Path resumeDir) {
        public String value(String key) {
            return values.getOrDefault(key, "");
        }

        public boolean on(String key) {
            return "true".equals(values.get(key));
        }

        /** The whole number of a field, or the default when blank. */
        public int number(String key, int otherwise) {
            String v = value(key);
            return v.isEmpty() ? otherwise : Integer.parseInt(v);
        }

        public List<String> list(String key) {
            List<String> out = new ArrayList<>();
            for (String item : LIST_SEPARATOR.split(value(key))) {
                if (!item.isEmpty()) {
                    out.add(item);
                }
            }
            return out;
        }
    }

    /** The form values with the defaults for the fields that have no value. */
    public static Map<String, String> effective(Bench bench, Map<String, String> values) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Bench.Field field : bench.fields()) {
            String value = values.get(field.key());
            if (value == null) {
                value = field.defaultValue() == null ? "" : field.defaultValue();
            }
            out.put(field.key(), value.strip());
        }
        return out;
    }

    public static Command build(Bench bench, Map<String, String> values, Workspace workspace) {
        Map<String, String> v = effective(bench, values);
        String resumeKey = bench.runs() == null ? null : bench.runs().resumeField();
        boolean resume = resumeKey != null && !v.getOrDefault(resumeKey, "").isEmpty();
        boolean resumeOnly = resume && bench.runs().resumeOnly();

        if (!resume) {
            for (Bench.Field field : bench.fields()) {
                if (field.required() && isUnset(field, v.get(field.key()))) {
                    throw RunnerException.badRequest(field.label() + " is required");
                }
            }
            if (!bench.requireOneOf().isEmpty()
                    && bench.requireOneOf().stream().allMatch(key -> isUnset(bench.field(key), v.get(key)))) {
                throw RunnerException.badRequest("Choose the size: " + String.join(", ", bench.requireOneOf().stream()
                        .map(key -> bench.field(key).label()).toList()));
            }
        }

        List<String> options = new ArrayList<>();
        Path resumeDir = null;
        for (Bench.Field field : bench.fields()) {
            String value = v.get(field.key());
            boolean emit = !resumeOnly || field.key().equals(resumeKey);
            switch (field.type()) {
                case "bool" -> {
                    String flag = bool(field, value) ? field.flag() : field.flagWhenFalse();
                    if (emit && flag != null) {
                        options.add(flag);
                    }
                }
                case "list" -> {
                    for (String item : LIST_SEPARATOR.split(value)) {
                        if (!item.isEmpty()) {
                            text(field, item);
                            if (emit && field.flag() != null) {
                                options.add(field.flag());
                                options.add(item);
                            }
                        }
                    }
                }
                case "run" -> {
                    if (!value.isEmpty()) {
                        resumeDir = workspace.run(bench, value);
                        if (field.flag() != null) {
                            options.add(field.flag());
                            options.add(bench.runs().resumeByPath() ? resumeDir.toString() : value);
                        }
                    }
                }
                case "checks" -> {
                    for (String item : LIST_SEPARATOR.split(value)) {
                        if (!item.isEmpty() && !field.options().contains(item)) {
                            throw RunnerException.badRequest(field.label() + ": '" + item + "' is not one of " + field.options());
                        }
                    }
                }
                case "preset" -> {
                    if (!value.isEmpty() && !"none".equals(value) && !workspace.presets(field).contains(value)) {
                        throw RunnerException.badRequest(field.label() + ": no preset '" + value + "'");
                    }
                }
                default -> {
                    if (!value.isEmpty()) {
                        check(field, value);
                        if (emit && field.flag() != null) {
                            options.add(field.flag());
                            options.add(value);
                        }
                    }
                }
            }
        }
        return new Command(List.copyOf(options), v, resume, resumeDir);
    }

    private static boolean isUnset(Bench.Field field, String value) {
        if ("bool".equals(field.type())) {
            return !bool(field, value);
        }
        return value == null || value.isEmpty();
    }

    private static boolean bool(Bench.Field field, String value) {
        return switch (value == null ? "" : value) {
            case "true" -> true;
            case "false", "" -> false;
            default -> throw RunnerException.badRequest(field.label() + ": expected true or false");
        };
    }

    private static void check(Bench.Field field, String value) {
        switch (field.type()) {
            case "number" -> {
                if (!INTEGER.matcher(value).matches()) {
                    throw RunnerException.badRequest(field.label() + ": expected a whole number, got '" + value + "'");
                }
            }
            case "decimal" -> {
                if (!DECIMAL.matcher(value).matches()) {
                    throw RunnerException.badRequest(field.label() + ": expected a number, got '" + value + "'");
                }
            }
            case "select" -> {
                if (!field.options().contains(value)) {
                    throw RunnerException.badRequest(field.label() + ": '" + value + "' is not one of " + field.options());
                }
            }
            default -> text(field, value);
        }
    }

    private static void text(Bench.Field field, String value) {
        if (value.length() > MAX_VALUE) {
            throw RunnerException.badRequest(field.label() + ": value too long");
        }
        if (value.startsWith("-")) {
            throw RunnerException.badRequest(field.label() + ": a value cannot start with '-'");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || FORBIDDEN.indexOf(c) >= 0) {
                throw RunnerException.badRequest(field.label() + ": the character '" + (c < 0x20 ? "\\u" + (int) c : c)
                        + "' is not allowed");
            }
        }
    }
}
