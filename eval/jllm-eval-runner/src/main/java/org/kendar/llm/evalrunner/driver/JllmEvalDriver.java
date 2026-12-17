package org.kendar.llm.evalrunner.driver;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.Tools;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.store.StoreImport;
import org.kendar.llm.evalrunner.store.StoreService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * jllm-eval through Maven with a tested model (target) and a judge, each with its own provider, model, endpoint and
 * key. Every setting comes from the form, else from the preset (a {@code NAME=VALUE} file of the presets folder), else
 * from the provider default. The model ids and the addresses are never assumed. Keys come from the environment:
 * {@code TARGET_API_KEY} / {@code JUDGE_API_KEY}, then the provider's own ({@code ANTHROPIC_API_KEY},
 * {@code NVIDIA_API_KEY}); a judge on the target's provider shares the target key. Ollama and llama.cpp use the key
 * {@code none}. Both endpoints are checked (they answer and serve the model) before Maven starts. The keys reach the
 * JVM only as environment variables of the Maven process. The run folders the suite wrote (with a summary.json) are
 * recorded in the store ({@code eval/data}) when Maven ends.
 */
final class JllmEvalDriver implements Driver {

    record ProviderDefaults(String ctx, String rpm, String thinking, String parallelism, String keyEnv) {
    }

    static final Map<String, ProviderDefaults> PROVIDERS = Map.of(
            "anthropic", new ProviderDefaults("200000", "300", "", "20", "ANTHROPIC_API_KEY"),
            "nvidia", new ProviderDefaults("16000", "10", "", "2", "NVIDIA_API_KEY"),
            "ollama", new ProviderDefaults("16000", "0", "minimal", "1", null),
            "llamacpp", new ProviderDefaults("16000", "0", "", "1", null));
    static final String NVIDIA_EXTRA = "Call tools only through the structured tool-calling interface with JSON arguments. "
            + "Never write a tool call as plain text or inside your reasoning.";
    private static final Pattern LINE = Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_]*)=(.*)$");
    private static final Pattern QUOTED = Pattern.compile("^\"(.*)\"$|^'(.*)'$");

    /** The settings: form value, else preset value, else default. */
    static final class Settings {
        private final Map<String, String> form;
        private final Map<String, String> preset;

        Settings(Map<String, String> form, Map<String, String> preset) {
            this.form = form;
            this.preset = preset;
        }

        String get(String name, String otherwise) {
            return get(name, otherwise, false);
        }

        /** {@code allowEmpty}: an empty preset value counts (e.g. TARGET_THINKING= turns the default off). */
        String get(String name, String otherwise, boolean allowEmpty) {
            String v = form.get(name);
            if (v != null && !v.isEmpty()) {
                return v;
            }
            if (preset.containsKey(name) && (!preset.get(name).isEmpty() || allowEmpty)) {
                return preset.get(name);
            }
            return otherwise;
        }

        String required(String name) {
            String v = get(name, "");
            if (v.isEmpty()) {
                throw RunnerException.badRequest(name + " is not set: give it in the form or in the preset");
            }
            return v;
        }
    }

    /** The {@code NAME=VALUE} lines of a preset; keys are refused. */
    static Map<String, String> readPreset(Path file) {
        Map<String, String> out = new LinkedHashMap<>();
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        for (String line : lines) {
            if (line.isBlank() || line.strip().startsWith("#")) {
                continue;
            }
            Matcher m = LINE.matcher(line);
            if (!m.matches()) {
                throw RunnerException.badRequest(file.getFileName() + ": bad line '" + line + "'");
            }
            String key = m.group(1);
            if (key.contains("API_KEY")) {
                throw RunnerException.badRequest(file.getFileName() + ": keys must not be in a preset (" + key + ")");
            }
            String value = m.group(2);
            Matcher q = QUOTED.matcher(value);
            if (q.matches()) {
                value = q.group(1) != null ? q.group(1) : q.group(2);
            }
            out.put(key, value);
        }
        return out;
    }

    record Role(String name, String provider, String model, String base, String ctx, String rpm, String thinking,
                String modelName, String key) {
    }

    @Override
    public Plan plan(Bench bench, CommandBuilder.Command command, Context context) {
        String mvn = Steps.tool("mvn", context.env());
        Bench.Field presetField = bench.fields().stream().filter(f -> "preset".equals(f.type())).findFirst().orElseThrow();
        String presetName = command.value(presetField.key());
        Map<String, String> preset = presetName.isEmpty() || "none".equals(presetName) ? Map.of()
                : readPreset(context.workspace().resolve(presetField.presetDir()).resolve(presetName));
        Settings s = new Settings(command.values(), preset);
        Map<String, String> env = context.env();

        String targetProvider = provider("TARGET_PROVIDER", s.get("TARGET_PROVIDER", "anthropic"));
        String judgeProvider = provider("JUDGE_PROVIDER", s.get("JUDGE_PROVIDER", targetProvider));
        ProviderDefaults td = PROVIDERS.get(targetProvider);
        ProviderDefaults jd = PROVIDERS.get(judgeProvider);
        String targetKey = key("TARGET", td, env);
        String judgeKey = key("JUDGE", jd, env);
        boolean sameProvider = targetProvider.equals(judgeProvider);
        if (jd.keyEnv() != null && judgeKey == null && sameProvider) {
            judgeKey = targetKey;
        }
        if (td.keyEnv() != null && targetKey == null) {
            throw new RunnerException(409, "missing_key", "No key for the target (" + targetProvider
                    + "): set TARGET_API_KEY or " + td.keyEnv() + " on the Environment page");
        }
        if (jd.keyEnv() != null && judgeKey == null) {
            throw new RunnerException(409, "missing_key", "No key for the judge (" + judgeProvider
                    + "): set JUDGE_API_KEY or " + jd.keyEnv() + " on the Environment page");
        }
        Role target = new Role("target", targetProvider, s.required("TARGET_MODEL"), trimSlash(s.required("TARGET_BASE")),
                s.get("TARGET_CTX_TOKENS", td.ctx()), s.get("TARGET_RPM", td.rpm()),
                s.get("TARGET_THINKING", td.thinking(), true), s.get("TARGET_MODEL_NAME", ""), targetKey);
        Role judge = new Role("judge", judgeProvider, s.required("JUDGE_MODEL"), trimSlash(s.required("JUDGE_BASE")),
                s.get("JUDGE_CTX_TOKENS", jd.ctx()), s.get("JUDGE_RPM", jd.rpm()),
                s.get("JUDGE_THINKING", jd.thinking(), true), s.get("JUDGE_MODEL_NAME", ""), judgeKey);

        String timeout = s.get("TIMEOUT_SECONDS", "300");
        String caseTimeout = s.get("CASE_TIMEOUT_SECONDS", timeout);
        String compaction = s.get("COMPACTION_CTX_TOKENS", "65536");
        String groups = s.get("TEST_GROUPS", "all").replaceAll("\\s", "");
        if (List.of(groups.split(",")).contains("all")) {
            groups = "smoke,full,strategy,compaction,unit";
        }
        String tests = s.get("TESTS", "");
        String trials = s.get("TRIALS", "1");
        String dirtyTree = s.get("DIRTY_TREE", "warn");
        if (!List.of("refuse", "warn", "allow").contains(dirtyTree)) {
            throw RunnerException.badRequest("DIRTY_TREE must be refuse, warn or allow (got '" + dirtyTree + "')");
        }
        String passK = s.get("PASS_K", "", true);
        String maxTrials = s.get("MAX_TRIALS", "2");
        boolean updateBaseline = "1".equals(s.get("UPDATE_BASELINE", "0"));
        boolean ignoreFailures = "1".equals(s.get("IGNORE_TEST_FAILURES", "1"));
        int parallelism = parseInt("PARALLELISM", s.get("PARALLELISM", td.parallelism()));
        String extra = s.get("SYSTEM_PROMPT_EXTRA", "nvidia".equals(targetProvider) ? NVIDIA_EXTRA : "none");

        List<String> evalArgs = new ArrayList<>();
        Map<String, String> secretEnv = new LinkedHashMap<>();
        if ("anthropic".equals(targetProvider)) {
            evalArgs.addAll(List.of("-Deval.target=anthropic", "-Deval.anthropic.baseUrl=" + target.base(),
                    "-Deval.anthropic.model=" + target.model(), "-Deval.anthropic.contextTokens=" + target.ctx(),
                    "-Deval.anthropic.timeoutSeconds=" + timeout, "-Deval.anthropic.maxRpm=" + target.rpm()));
            if (!target.thinking().isEmpty()) {
                evalArgs.add("-Deval.anthropic.thinking=" + target.thinking());
            }
            secretEnv.put("EVAL_ANTHROPIC_APIKEY", target.key());
        } else {
            String r = "eval.remote." + targetProvider;
            evalArgs.addAll(List.of("-Deval.target=remote." + targetProvider, "-D" + r + ".protocol=openai",
                    "-D" + r + ".baseUrl=" + target.base() + "/v1", "-D" + r + ".model=" + target.model(),
                    "-D" + r + ".contextTokens=" + target.ctx(), "-D" + r + ".smallModel=false",
                    "-D" + r + ".timeoutSeconds=" + timeout, "-D" + r + ".maxRpm=" + target.rpm()));
            if (!target.thinking().isEmpty()) {
                evalArgs.add("-D" + r + ".thinking=" + target.thinking());
            }
            secretEnv.put("EVAL_REMOTE_" + targetProvider.toUpperCase() + "_APIKEY", orNone(target.key()));
        }
        if ("anthropic".equals(judgeProvider)) {
            evalArgs.addAll(List.of("-Deval.judge=anthropic", "-Deval.judge.anthropic.model=" + judge.model()));
            if (!"anthropic".equals(targetProvider)) {
                evalArgs.addAll(List.of("-Deval.anthropic.baseUrl=" + judge.base(),
                        "-Deval.anthropic.contextTokens=" + judge.ctx(), "-Deval.anthropic.timeoutSeconds=" + timeout,
                        "-Deval.anthropic.maxRpm=" + judge.rpm()));
            }
            if (!judge.thinking().isEmpty()) {
                evalArgs.add("-Deval.judge.anthropic.thinking=" + judge.thinking());
            }
            secretEnv.put("EVAL_JUDGE_ANTHROPIC_APIKEY", judge.key());
        } else {
            evalArgs.addAll(List.of("-Deval.judge=openai", "-Deval.judge.openai.name=" + judgeProvider,
                    "-Deval.judge.openai.baseUrl=" + judge.base() + "/v1", "-Deval.judge.openai.model=" + judge.model(),
                    "-Deval.judge.openai.contextTokens=" + judge.ctx(), "-Deval.judge.openai.timeoutSeconds=" + timeout,
                    "-Deval.judge.openai.maxRpm=" + judge.rpm()));
            if (!judge.thinking().isEmpty()) {
                evalArgs.add("-Deval.judge.openai.thinking=" + judge.thinking());
            }
            secretEnv.put("EVAL_JUDGE_OPENAI_APIKEY", orNone(judge.key()));
        }
        if (!target.modelName().isEmpty()) {
            evalArgs.add("-Deval.target.modelName=" + target.modelName());
        }
        if (!judge.modelName().isEmpty()) {
            evalArgs.add("-Deval.judge.modelName=" + judge.modelName());
        }
        Map<String, String> plainEnv = new LinkedHashMap<>();
        if (!"none".equals(extra)) {
            plainEnv.put("EVAL_SYSTEMPROMPT_EXTRA", extra);
        }
        if (!tests.isEmpty()) {
            evalArgs.add("-Dtest=" + tests);
        }
        if (!passK.isEmpty()) {
            evalArgs.add("-Deval.passK=" + passK);
        }

        Path pom = context.workspace().resolve("pom.xml");
        List<String> mvnCommand = Steps.cmd(mvn, "-B", "-ntp", "-f", pom.toString(), "-Peval", "-pl", "eval/jllm-eval",
                "-am", "test", "-Dgroups=" + groups, "-Drun.parallelism=" + parallelism,
                "-Drun.parallel.enabled=" + (parallelism > 1), "-Drun.parallel.classes=" + (parallelism > 1 ? "concurrent" : "same_thread"),
                "-Dsurefire.failIfNoSpecifiedTests=false", "-Dmaven.test.failure.ignore=" + ignoreFailures, evalArgs,
                "-Deval.fast=target", "-Deval.trials=" + trials, "-Deval.maxTrials=" + maxTrials,
                "-Deval.updateBaseline=" + updateBaseline, "-Deval.dirtyTree=" + dirtyTree,
                "-Deval.caseTimeoutSeconds=" + caseTimeout, "-Deval.compaction.contextTokens=" + compaction,
                "-Deval.timeout.warmup=" + timeout);

        String javaHome = env.getOrDefault("JAVA_HOME", Tools.javaHome().toString());
        String summary = Steps.lines(
                "# preset: " + (preset.isEmpty() ? "none" : presetName),
                "# target: " + describe(target) + "   judge: " + describe(judge) + "   key: "
                        + (jd.keyEnv() == null ? "none" : sameProvider && judgeKey.equals(targetKey) ? "shared" : "own"),
                "# groups: " + groups + "  tests: " + (tests.isEmpty() ? "all" : tests) + "  trials: " + trials
                        + "  max trials: " + maxTrials + "  timeout: " + timeout + "s  case timeout: " + caseTimeout
                        + "s  parallelism: " + parallelism + "  dirty tree: " + dirtyTree,
                "# keys as " + String.join(", ", secretEnv.keySet()) + "; JAVA_HOME=" + javaHome,
                "# endpoints checked first: " + target.base() + " and " + judge.base(),
                Steps.show(mvnCommand));
        Map<String, String> runEnv = new HashMap<>(secretEnv);
        runEnv.putAll(plainEnv);
        runEnv.put("JAVA_HOME", javaHome);
        return new Plan(summary, plainEnv, job -> {
            if (!checkModel(job, target) || !checkModel(job, judge)) {
                return 1;
            }
            Path repo = context.workspace().root();
            List<Path> before = StoreImport.jllmEvalRuns(repo);
            int exit = job.exec(mvnCommand, repo, runEnv);
            job.log("Results: " + context.workspace().relative(context.workspace().resolve("eval/jllm-eval/eval-results")));
            StoreService store = new StoreService(repo);
            for (Path run : StoreImport.jllmEvalRuns(repo)) {
                if (!before.contains(run)) {
                    StoreImport.fromJllmEval(repo, run, List.of(job.jobId())).ifPresent(r -> {
                        store.record(r);
                        job.log("recorded in eval/data: jllm-eval run " + r.run().id());
                    });
                }
            }
            return exit;
        });
    }

    /** The endpoint answers and serves the model (the key goes in a header and is never logged). */
    private static boolean checkModel(org.kendar.llm.evalrunner.job.JobManager.JobContext job, Role role)
            throws InterruptedException {
        Map<String, String> headers = new HashMap<>();
        String url;
        if ("anthropic".equals(role.provider())) {
            url = role.base() + "/v1/models?limit=1000";
            headers.put("x-api-key", role.key());
            headers.put("anthropic-version", "2023-06-01");
        } else {
            url = role.base() + "/v1/models";
            if (role.key() != null) {
                headers.put("Authorization", "Bearer " + role.key());
            }
        }
        job.log("check " + role.name() + ": GET " + url);
        Http.Answer answer = Http.get(url, headers, 20);
        String where = role.provider() + " at " + role.base();
        if (answer.status() == 0) {
            job.log("ERROR: " + role.name() + ": " + where + " not reachable (" + answer.json().path("message").asText() + ")");
            return false;
        }
        if (answer.status() == 401 || answer.status() == 403) {
            job.log("ERROR: " + role.name() + ": " + where + " rejected the key (HTTP " + answer.status() + ")");
            return false;
        }
        if (answer.status() != 200) {
            job.log("ERROR: " + role.name() + ": " + where + " answered HTTP " + answer.status());
            return false;
        }
        for (JsonNode model : answer.json().path("data")) {
            if (role.model().equals(model.path("id").asText())) {
                job.log(role.name() + ": " + role.model() + " served by " + where);
                return true;
            }
        }
        job.log("ERROR: " + role.name() + ": model '" + role.model() + "' not served by " + where);
        return false;
    }

    private static String provider(String name, String value) {
        if (!PROVIDERS.containsKey(value)) {
            throw RunnerException.badRequest(name + ": must be anthropic, nvidia, ollama or llamacpp (got '" + value + "')");
        }
        return value;
    }

    /** The role variable, then the provider variable; ollama and llama.cpp use "none". */
    private static String key(String role, ProviderDefaults defaults, Map<String, String> env) {
        if (defaults.keyEnv() == null) {
            return "none";
        }
        String v = env.get(role + "_API_KEY");
        if (v == null || v.isEmpty()) {
            v = env.get(defaults.keyEnv());
        }
        return v == null || v.isEmpty() ? null : v;
    }

    private static String describe(Role role) {
        return role.provider() + " " + role.model() + (role.modelName().isEmpty() ? "" : " as " + role.modelName())
                + " (thinking " + (role.thinking().isEmpty() ? "default" : role.thinking()) + ", ctx " + role.ctx()
                + ", rpm " + role.rpm() + ")";
    }

    private static String trimSlash(String base) {
        return base.replaceAll("/+$", "");
    }

    private static String orNone(String key) {
        return key == null ? "none" : key;
    }

    private static int parseInt(String name, String value) {
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            throw RunnerException.badRequest(name + ": expected a whole number, got '" + value + "'");
        }
    }
}
