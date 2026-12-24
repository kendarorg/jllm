package org.kendar.llm.js;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** One open engine applies the limits each run brings, not those it was opened with. */
class PerRunLimitsTest {

    private static final String DEEP = "const f = n => n === 0 ? 0 : 1 + f(n - 1); return f(400);";

    private static JsResult run(JsSandbox box, String code, int timeout, String... limits) {
        return box.run(ScriptRequest.of(code, timeout).withLimits(JsTest.settingsFor(box.profileName(), limits)));
    }

    private static JsSandbox box(String engine) {
        Assumptions.assumeTrue(!engine.equals("isolated") || JsTest.isolateAvailable(), "no isolate on this platform");
        return JsTest.box(engine);
    }

    @ParameterizedTest
    @ValueSource(strings = {"isolated", "constrained"})
    void theTimesAreThoseOfTheRun(String engine) {
        try (JsSandbox box = box(engine)) {
            String loop = "while (true) {}";
            JsResult script = run(box, loop, 60, "maxTimeoutSeconds", "1", "statementLimit", "9000000000000");
            assertTrue(script.error().contains("longer than 1 seconds"), script.error());
            JsResult wall = run(box, loop, 60, "maxWallSeconds", "1", "statementLimit", "9000000000000");
            assertTrue(wall.error().contains("1 seconds in total"), wall.error());
            assertTrue(run(box, "return 1;", 30).ok(), "the next run has its own limits");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"isolated", "constrained"})
    void theCallDepthIsThatOfTheRun(String engine) {
        try (JsSandbox box = box(engine)) {
            Assumptions.assumeTrue(engine.equals("isolated") || GraalProbe.probe().sandboxLimits(),
                    "this runtime has no such limit");
            assertTrue(run(box, DEEP, 30).ok());
            JsResult deep = run(box, DEEP, 30, "maxStackFrames", "100");
            assertTrue(deep.error().contains("deeper than 100 frames"), deep.error());
            assertTrue(run(box, DEEP, 30).ok(), "the next run has its own limits");
        }
    }

    @Test
    void theStatementLimitIsThatOfTheRun() {
        try (JsSandbox box = box("constrained")) {
            String code = "let n = 0; for (let i = 0; i < 20000; i++) n += i; return n;";
            assertTrue(run(box, code, 30).ok());
            JsResult r = run(box, code, 30, "statementLimit", "1000");
            assertTrue(r.error().contains("more than 1000 statements"), r.error());
            assertTrue(run(box, code, 30).ok());
        }
    }
}
