package org.kendar.llm.audit.siem;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SiemSinksTest {
    private static final String P = SiemSinks.PREFIX;

    @Test
    void offByDefault() {
        assertFalse(SiemSinks.enabled(Map.of()));
        assertNull(SiemSinks.sink(Map.of(P + "type", "none")));
    }

    @Test
    void buildsEachType() {
        assertInstanceOf(SplunkHecSink.class, SiemSinks.sink(Map.of(P + "type", "splunk", P + "url", "http://h:8088/x", P + "token", "t")));
        assertInstanceOf(ElasticBulkSink.class, SiemSinks.sink(Map.of(P + "type", "elastic", P + "url", "http://h:9200")));
        assertInstanceOf(HttpJsonSink.class, SiemSinks.sink(Map.of(P + "type", "http", P + "url", "http://h/x")));
        assertInstanceOf(SyslogSink.class, SiemSinks.sink(Map.of(P + "type", "syslog", P + "host", "h", P + "transport", "udp")));
    }

    @Test
    void wrongValuesNameTheKey() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SiemSinks.sink(Map.of(P + "type", "x"))).getMessage().contains(P + "type"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SiemSinks.sink(Map.of(P + "type", "splunk", P + "url", "http://h"))).getMessage().contains(P + "token"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SiemSinks.options(Map.of(P + "queue", "0"))).getMessage().contains(P + "queue"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SiemSinks.options(Map.of(P + "onFull", "x"))).getMessage().contains(P + "onFull"));
    }

    @Test
    void optionsDefaultsAndBlock() {
        assertEquals(ForwardingAuditStore.Options.defaults(), SiemSinks.options(Map.of()));
        assertTrue(SiemSinks.options(Map.of(P + "onFull", "block")).blockOnFull());
    }
}
