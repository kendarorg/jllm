package org.kendar.llm.evalrunner.driver;

import org.kendar.llm.evalrunner.RunnerException;

import java.util.Map;
import java.util.Set;

/** The drivers by the name {@code benches.json} gives them. */
public final class Drivers {

    private static final Map<String, Driver> ALL = Map.of(
            "jllm-eval", new JllmEvalDriver(),
            "harness-bench", new HarnessBenchDriver(),
            "swe-jllm", new SweJllmDriver(),
            "swe-mini", new SweAgentDriver("mini"),
            "swe-opencode", new SweAgentDriver("opencode"),
            "llama-server", new LlamaServerDriver(),
            "reports", new ReportsDriver());

    private Drivers() {
    }

    public static Driver get(String name) {
        Driver driver = ALL.get(name);
        if (driver == null) {
            throw new RunnerException(500, "no_driver", "No driver '" + name + "'");
        }
        return driver;
    }

    public static Set<String> names() {
        return ALL.keySet();
    }
}
