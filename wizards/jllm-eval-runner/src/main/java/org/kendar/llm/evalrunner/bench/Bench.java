package org.kendar.llm.evalrunner.bench;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * One evaluation or benchmark the runner can start: the driver that runs it, the options it takes as form fields, and
 * where its runs land. Defined in {@code benches.json}.
 *
 * @param id           stable id, used in the API and in the saved values
 * @param title        display name
 * @param combo        benches with the same combo share one page, chosen by a select; null for a page of its own
 * @param agent        the option of the bench in the select of its combo
 * @param group        display group
 * @param summary      one paragraph on what it is
 * @param docs         README path, relative to the repository root
 * @param workdir      working directory of the commands, relative to the repository root
 * @param driver       the {@code org.kendar.llm.evalrunner.driver} that runs it
 * @param requires     checks that must pass before a start ({@code uv}, {@code docker}, {@code mvn}, {@code cliJar})
 * @param keys         the key variables the bench reads from the environment
 * @param runs         where the runs land and how one is resumed; null when it has no resumable runs
 * @param requireOneOf field keys of which at least one must be set (not on a resume)
 * @param fields       the options
 */
public record Bench(String id, String title, String combo, String agent, String group, String summary, String docs, String workdir,
                    String driver, List<String> requires, List<String> keys, Runs runs,
                    List<String> requireOneOf, List<Field> fields) {

    public Bench {
        requires = requires == null ? List.of() : List.copyOf(requires);
        keys = keys == null ? List.of() : List.copyOf(keys);
        requireOneOf = requireOneOf == null ? List.of() : List.copyOf(requireOneOf);
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    /**
     * @param dirs         run folders, relative to the repository root
     * @param resumeField  the field that names the run to resume
     * @param resumeOnly   on a resume, pass only the resume option (the runner refuses changed options)
     * @param resumeByPath the resume option takes the run folder path, not the run id
     */
    public record Runs(List<String> dirs, String resumeField, boolean resumeOnly, boolean resumeByPath) {
        public Runs {
            dirs = dirs == null ? List.of() : List.copyOf(dirs);
        }
    }

    /**
     * One option.
     *
     * @param type          text, number (integer), decimal, select, bool, list (repeated flag), checks (any of {@code options}, one checkbox each, read by the driver), preset (file of
     *                      {@code presetDir}), run (a run folder of {@link Runs#dirs})
     * @param flag          the option of the command line; null when the driver reads the value itself
     * @param flagWhenFalse the option passed when a bool is false
     */
    public record Field(String key, String label, String section, String type, List<String> options,
                        List<String> suggestions, String flag, String flagWhenFalse,
                        @JsonProperty("default") String defaultValue, boolean required, boolean advanced,
                        String placeholder, String help, String presetDir) {
        public Field {
            options = options == null ? List.of() : List.copyOf(options);
            suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
        }
    }

    public Field field(String key) {
        return fields.stream().filter(f -> f.key().equals(key)).findFirst().orElse(null);
    }
}
