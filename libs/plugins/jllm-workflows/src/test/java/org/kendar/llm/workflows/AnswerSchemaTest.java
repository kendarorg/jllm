package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AnswerSchemaTest {
    private static JsonNode j(String s) {
        return Json.parse(s.replace('\'', '"'));
    }

    private static final String PERSON = "{'type':'object','required':['name','age'],'additionalProperties':false,"
            + "'properties':{'name':{'type':'string','minLength':1},'age':{'type':'integer','minimum':0},"
            + "'tags':{'type':'array','items':{'type':'string'},'maxItems':2}}}";

    private static void fits(String schema, String answer) {
        assertNotNull(AnswerSchema.validate(j(schema), answer.replace('\'', '"')));
    }

    private static FlowException refuses(String schema, String answer) {
        FlowException e = assertThrows(FlowException.class, () -> AnswerSchema.validate(j(schema), answer.replace('\'', '"')));
        assertEquals(FlowException.Kind.SHAPE, e.kind());
        return e;
    }

    @Test
    void acceptsAnAnswerThatFits() {
        fits(PERSON, "{'name':'Ann','age':3,'tags':['a']}");
        fits(PERSON, "```json\n{'name':'Ann','age':3}\n```");
    }

    @Test
    void refusesWithThePathOfTheProblem() {
        assertTrue(refuses(PERSON, "{'name':'Ann'}").getMessage().contains("/age is required"));
        assertTrue(refuses(PERSON, "{'name':'','age':1}").getMessage().contains("/name"));
        assertTrue(refuses(PERSON, "{'name':'A','age':1.5}").getMessage().contains("/age"));
        assertTrue(refuses(PERSON, "{'name':'A','age':1,'x':1}").getMessage().contains("/x is not allowed"));
        assertTrue(refuses(PERSON, "{'name':'A','age':1,'tags':['a','b','c']}").getMessage().contains("/tags"));
        refuses(PERSON, "not json");
        refuses(PERSON, "");
    }

    @Test
    void combinatorsEnumConstAndLocalRefs() {
        String s = "{'$defs':{'n':{'type':'number','minimum':1}},'type':'object','properties':{"
                + "'a':{'$ref':'#/$defs/n'},'k':{'enum':['x','y']},'c':{'const':7},"
                + "'u':{'oneOf':[{'type':'string'},{'type':'number'}]},'z':{'not':{'type':'null'}}}}";
        fits(s, "{'a':2,'k':'x','c':7,'u':'s','z':1}");
        refuses(s, "{'a':0}");
        refuses(s, "{'k':'q'}");
        refuses(s, "{'c':8}");
        refuses(s, "{'u':true}");
        refuses(s, "{'z':null}");
    }

    @Test
    void arrayAtTheRootAndTypeLists() {
        fits("{'type':'array','items':{'type':['string','null']},'uniqueItems':true}", "['a',null]");
        refuses("{'type':'array','items':{'type':'string'},'uniqueItems':true}", "['a','a']");
        refuses("{'type':'array'}", "{'a':1}");
    }

    @Test
    void checkRefusesWhatIsNotSupported() {
        assertTrue(AnswerSchema.check(j("{'type':'object'}")).isEmpty());
        assertFalse(AnswerSchema.check(j("{'typo':1}")).isEmpty());
        assertFalse(AnswerSchema.check(j("{'type':'strng'}")).isEmpty());
        assertFalse(AnswerSchema.check(j("{'$id':'http://x/y'}")).isEmpty());
        assertFalse(AnswerSchema.check(j("{'properties':{'a':{'pattern':'('}}}")).isEmpty());
        assertFalse(AnswerSchema.check(j("{'required':'a'}")).isEmpty());
        assertFalse(AnswerSchema.check(j("[]")).isEmpty());
    }

    @Test
    void remoteAndBrokenRefsAreRefusedAndNothingIsFetched() {
        for (String ref : new String[]{"http://169.254.169.254/x", "https://evil.example/s.json", "file:///etc/passwd",
                "other.json#/a", "#/nope"}) {
            List<String> p = AnswerSchema.check(j("{'properties':{'a':{'$ref':'" + ref + "'}}}"));
            assertFalse(p.isEmpty(), ref);
        }
        assertFalse(AnswerSchema.check(j("{'$defs':{'a':{'$ref':'#/$defs/b'},'b':{'$ref':'#/$defs/a'}},'$ref':'#/$defs/a'}")).isEmpty());
        // evaluation of a bad schema is refused outright
        FlowException e = assertThrows(FlowException.class,
                () -> AnswerSchema.validate(j("{'$ref':'http://x/y'}"), "{}"));
        assertEquals(FlowException.Kind.INVALID_FLOW, e.kind());
    }

    @Test
    void sizeAndDepthLimits() {
        StringBuilder deep = new StringBuilder();
        int n = AnswerSchema.MAX_NESTING + 2;
        for (int i = 0; i < n; i++) deep.append("{'type':'array','items':");
        deep.append("{'type':'string'}");
        for (int i = 0; i < n; i++) deep.append('}');
        assertTrue(AnswerSchema.check(j(deep.toString())).stream().anyMatch(m -> m.contains("deeper")));

        StringBuilder big = new StringBuilder("{'enum':[");
        for (int i = 0; i < 6000; i++) big.append(i == 0 ? "" : ",").append("'value-").append(i).append("'");
        big.append("]}");
        assertTrue(AnswerSchema.check(j(big.toString())).stream().anyMatch(m -> m.contains("larger")));

        StringBuilder many = new StringBuilder("{'properties':{");
        for (int i = 0; i < AnswerSchema.MAX_NODES + 5; i++) many.append(i == 0 ? "" : ",").append("'p").append(i).append("':true");
        many.append("}}");
        assertFalse(AnswerSchema.check(j(many.toString())).isEmpty());

        assertFalse(AnswerSchema.check(j("{'pattern':'" + "a".repeat(AnswerSchema.MAX_PATTERN + 1) + "'}")).isEmpty());
    }

    @Test
    void anAnswerNestedTooDeepOrTooLongIsRefusedNotCrashed() {
        String rec = "{'type':'object','properties':{'a':{'$ref':'#'}}}";
        StringBuilder a = new StringBuilder();
        for (int i = 0; i < 200; i++) a.append("{\"a\":");
        a.append("{}");
        for (int i = 0; i < 200; i++) a.append('}');
        FlowException e = refuses(rec, a.toString());
        assertTrue(e.getMessage().contains("complex"));
        refuses("{'type':'string'}", "\"" + "x".repeat(AnswerSchema.MAX_ANSWER_CHARS) + "\"");
    }

    @Test
    void aCatastrophicPatternEndsInsteadOfHanging() {
        String s = "{'type':'string','pattern':'(x+x+)+y'}";
        long t0 = System.nanoTime();
        FlowException e = refuses(s, "\"" + "x".repeat(80) + "\"");
        assertNotNull(e.getMessage());
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 20_000);
    }

    // ---- as a task answer type inside a flow, with the usual retry

    private static FlowDef flow(String answer) {
        return FlowDef.parse(("{'name':'f','start':'a','tasks':{'t':{'agent':'x','prompt':'give','clarify':false,"
                + "'answer':" + answer + "}},'steps':{'a':{'type':'task','task':'t','next':'e','retries':2},"
                + "'e':{'type':'finish','result':{'r':'{{steps.a.age}}'}}}}").replace('\'', '"'));
    }

    @Test
    void aWrongAnswerIsRetriedLikeAnyShapeError() {
        AtomicInteger calls = new AtomicInteger();
        List<String> replies = new ArrayList<>(List.of("{'age':'old'}", "nope", "{'name':'Ann','age':4}"));
        var reg = new Registry().model(Models.text(c -> replies.get(calls.getAndIncrement()).replace('\'', '"')));
        FlowDef f = flow("{'jsonSchema':" + PERSON + "}");
        assertTrue(FlowValidator.check(f, reg).isEmpty(), FlowValidator.check(f, reg).toString());
        var r = FlowEngine.simple(reg).run(f, Json.parse("{}"), "ann");
        assertEquals(FlowEngine.Status.COMPLETED, r.status());
        assertEquals("4", r.result().path("r").asText());
        assertEquals(3, calls.get());
    }

    @Test
    void retriesRunOutThenTheFlowFails() {
        var reg = new Registry().model(Models.text(c -> "{}"));
        var r = FlowEngine.simple(reg).run(flow("{'jsonSchema':" + PERSON + "}"), Json.parse("{}"), "ann");
        assertEquals(FlowEngine.Status.FAILED, r.status());
    }

    @Test
    void theValidatorChecksTheSchemaAtSaveTime() {
        List<String> p = FlowValidator.check(flow("{'jsonSchema':{'$ref':'http://x/y'}}"), new Registry());
        assertTrue(p.stream().anyMatch(m -> m.startsWith("task 't': answer ") && m.contains("remote")), p.toString());
        // a field that happens to be called jsonSchema is still a field map
        assertTrue(FlowValidator.check(flow("{'jsonSchema':'string'}"), new Registry()).isEmpty());
        assertFalse(FlowValidator.check(flow("{'jsonSchema':'strng'}"), new Registry()).isEmpty());
    }
}
