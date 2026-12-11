package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.kendar.llm.js.ScriptEngine;
import org.kendar.llm.js.ScriptEngineParityBase;

/**
 * The container engine against the shared policy parity checks of jllm-js, with a fake runner that plays the parity
 * script: the same five calls, the same decisions must come out as from the in-process engines.
 */
class FakeRunnerParityTest extends ScriptEngineParityBase {

    @Override
    protected ScriptEngine engine() {
        FakeRunner runner = new FakeRunner(r -> {
            if (!SCRIPT.equals(r.start.path("code").asText())) throw new IllegalStateException("unexpected script");
            ArrayNode out = Wire.MAPPER.createArrayNode();
            String[][] steps = {{"a", "{\"x\":1}"}, {"b", "{}"}, {"a", "{\"x\":9}"}, {"a", "{\"x\":2}"}, {"a", "{\"x\":3}"}};
            int n = 0;
            for (String[] s : steps) {
                JsonNode res = r.call(++n, s[0], s[1]);
                out.add(res.path("ok").asBoolean() ? res.path("value").asText() : "E:" + res.path("error").asText());
            }
            r.done(true, Wire.MAPPER.writeValueAsString(out), "", null);
        });
        return new ContainerScriptEngine(Fixtures.settings(300, 200, 4), Fixtures.fast(), runner);
    }
}
