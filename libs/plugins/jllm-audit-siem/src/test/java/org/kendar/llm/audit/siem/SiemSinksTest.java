package org.kendar.llm.audit.siem;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlStores;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SiemSinksTest {
    private static final String P = SiemSinks.PREFIX;

    @TempDir
    Path tmp;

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
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SiemSinks.options(Map.of(P + "batch", "0"))).getMessage().contains(P + "batch"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SiemSinks.options(Map.of(P + "pollMs", "0"))).getMessage().contains(P + "pollMs"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SiemSinks.options(Map.of(P + "start", "x"))).getMessage().contains(P + "start"));
    }

    @Test
    void optionsDefaultsStartAndName() {
        assertEquals(ForwardingAuditStore.Options.defaults(), SiemSinks.options(Map.of()));
        assertEquals(ForwardingAuditStore.Start.BEGINNING, SiemSinks.options(Map.of(P + "start", "beginning")).start());
        assertEquals("splunk", SiemSinks.name(Map.of(P + "type", "splunk")));
        assertEquals("soc", SiemSinks.name(Map.of(P + "type", "splunk", P + "name", " soc ")));
    }

    @Test
    void wrapNeedsASequencedStore() {
        Map<String, String> http = Map.of(P + "type", "http", P + "url", "http://127.0.0.1:9/x");
        AuditStore plain = new AuditStore() {
            @Override
            public void append(List<AuditRecord> records) {
            }

            @Override
            public List<AuditRecord> query(AuditQuery q) {
                return List.of();
            }

            @Override
            public int purgeBefore(Instant cutoff) {
                return 0;
            }

            @Override
            public AuditVerification verify() {
                return AuditVerification.valid(0, null);
            }

            @Override
            public java.util.Optional<org.kendar.llm.harness.audit.AuditHead> head() {
                return java.util.Optional.empty();
            }

            @Override
            public long failures() {
                return 0;
            }

            @Override
            public void close() {
            }
        };
        assertSame(plain, SiemSinks.wrap(plain, Map.of()), "off: the store itself");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SiemSinks.wrap(plain, http)).getMessage()
                .contains("SQL audit store"));
        try (SqlStores sql = SqlStores.open(SqlConfig.sqliteFile(tmp.resolve("a.db")), null)) {
            AuditStore wrapped = SiemSinks.wrap(sql.audit(), http);
            ForwardingAuditStore f = assertInstanceOf(ForwardingAuditStore.class, wrapped);
            assertEquals("http", f.name());
            assertTrue(sql.audit().cursor("http").isPresent());
            f.stop();
        }
    }
}
