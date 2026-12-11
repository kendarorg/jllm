package org.kendar.llm.js;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Nested;

/** The in-process engines against the shared policy parity checks. */
class InProcessParityTest {

    @Nested
    class Constrained extends ScriptEngineParityBase {
        @Override
        protected ScriptEngine engine() {
            return JsTest.box("constrained");
        }
    }

    @Nested
    class Isolated extends ScriptEngineParityBase {
        @Override
        protected ScriptEngine engine() {
            Assumptions.assumeTrue(JsTest.isolateAvailable(), "no isolate on this platform");
            return JsTest.box("isolated");
        }
    }
}
