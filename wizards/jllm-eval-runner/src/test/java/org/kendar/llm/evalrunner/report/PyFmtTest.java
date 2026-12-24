package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PyFmtTest {
    @Test
    void costIsADashWhenUnknownOrUnpriced() {
        assertEquals("-", PyFmt.cost(null, 10L, 2));
        assertEquals("-", PyFmt.cost(0.0, 10L, 2));
        assertEquals("0.00", PyFmt.cost(0.0, 0L, 2));
        assertEquals("0.00", PyFmt.cost(0.0, null, 2));
        assertEquals("1.2500", PyFmt.cost(1.25, 10L, 4));
    }

    @Test
    void fixedRoundsTheBinaryValueHalfEven() {
        assertEquals("0.12", PyFmt.fixed(0.125, 2));
        assertEquals("2.67", PyFmt.fixed(2.675, 2));
        assertEquals("2", PyFmt.fixed(2.5, 0));
        assertEquals("4", PyFmt.fixed(3.5, 0));
        assertEquals("1.0050", PyFmt.fixed(1.005, 4));
        assertEquals("-0.00", PyFmt.fixed(-0.001, 2));
        assertEquals("33.3%", PyFmt.percent(1.0 / 3, 1));
        assertEquals("100.0%", PyFmt.percent(1.0, 1));
    }

    @Test
    void humanAndDuration() {
        assertEquals("999", PyFmt.human(999));
        assertEquals("51.8k", PyFmt.human(51820));
        assertEquals("32.5M", PyFmt.human(32451299));
        assertEquals("-", PyFmt.duration(null));
        assertEquals("42s", PyFmt.duration(42L));
        assertEquals("15m 02s", PyFmt.duration(902L));
        assertEquals("13h 20m", PyFmt.duration(48000L));
    }

    @Test
    void reprOfJsonValues() throws Exception {
        var v = new ObjectMapper().readTree("{\"a\":[\"x\",\"it's\",1,2.0,null,true,false],\"b\":{}}");
        assertEquals("{'a': ['x', \"it's\", 1, 2.0, None, True, False], 'b': {}}", PyFmt.repr(v));
        assertEquals("1e-05", PyFmt.floatRepr(1e-5));
        assertEquals("0.0001", PyFmt.floatRepr(1e-4));
        assertEquals("1e+16", PyFmt.floatRepr(1e16));
        assertEquals("1234567890123456.0", PyFmt.floatRepr(1234567890123456.0));
        assertEquals("0.1", PyFmt.floatRepr(0.1));
        assertEquals("-0.5", PyFmt.floatRepr(-0.5));
    }

    @Test
    void jsonDumps() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("s", "caf\u00e9 \"q\"\n");
        m.put("n", null);
        m.put("f", 0.72);
        m.put("i", 3L);
        m.put("l", List.of("a"));
        assertEquals("{\"s\":\"caf\\u00e9 \\\"q\\\"\\n\",\"n\":null,\"f\":0.72,\"i\":3,\"l\":[\"a\"]}", PyFmt.json(m, true));
        assertEquals("{\"s\": \"caf\\u00e9 \\\"q\\\"\\n\", \"n\": null, \"f\": 0.72, \"i\": 3, \"l\": [\"a\"]}", PyFmt.json(m, false));
    }

    @Test
    void splitLinesAndSums() {
        assertEquals(List.of("a", "b", "", "c"), PyFmt.splitLines("a\r\nb\n\rc\n"));
        FloatSum s = new FloatSum();
        for (int i = 0; i < 10; i++) {
            s.add(0.1);
        }
        assertEquals(1.0, s.value());
    }
}
