package org.kendar.llm.audit.siem;

import org.kendar.llm.harness.audit.AuditRecord;

import java.io.IOException;
import java.util.List;

/** A destination for audit records. {@link #send} throws on failure so the forwarder can retry the batch. */
public interface SiemSink extends AutoCloseable {

    /** Delivers the batch, in order. */
    void send(List<AuditRecord> batch) throws IOException;

    @Override
    default void close() {
    }
}
