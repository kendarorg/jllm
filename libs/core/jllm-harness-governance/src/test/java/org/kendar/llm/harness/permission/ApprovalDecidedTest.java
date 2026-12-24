package org.kendar.llm.harness.permission;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** Every shown dialog is reported once to the listener (the audit trail), with how it was decided. */
class ApprovalDecidedTest {

    @Test
    void answeredTimedOutAndCancelledDialogsAreReported() {
        ApprovalService a = new ApprovalService(1);
        List<ApprovalService.Decided> seen = new CopyOnWriteArrayList<>();
        a.onDecided(seen::add);

        var d = a.await("c1", "tool", "bash", "rm -rf x", null,
                p -> a.resolve("c1", p.id(), true, null, true, false), () -> false);
        assertTrue(d.approved());
        a.await("c1", "host", "Allow web access to example.com", "", null, null, () -> false); // times out
        a.await("c1", "tool", "write_file", "", null, null, () -> true); // cancelled before shown: not reported
        a.await("c1", "tool", "write_file", "", null, p -> {
        }, new java.util.function.BooleanSupplier() {
            int n;

            @Override
            public boolean getAsBoolean() {
                return n++ > 1; // cancelled while shown
            }
        });

        assertEquals(3, seen.size());
        assertEquals("user", seen.get(0).how());
        assertTrue(seen.get(0).decision().approved());
        assertTrue(seen.get(0).decision().remember());
        assertEquals("bash", seen.get(0).approval().title());
        assertEquals("timeout", seen.get(1).how());
        assertFalse(seen.get(1).decision().approved());
        assertEquals("cancelled", seen.get(2).how());
    }

    @Test
    void aFailingListenerDoesNotChangeTheDecision() {
        ApprovalService a = new ApprovalService(5);
        a.onDecided(x -> {
            throw new IllegalStateException("boom");
        });
        var d = a.await("c1", "tool", "bash", "", null, p -> a.resolve("c1", p.id(), true, null, false, false),
                () -> false);
        assertTrue(d.approved());
    }

    @Test
    void aGrantThatCannotBeRecordedIsRejected() {
        ApprovalService a = new ApprovalService(5);
        a.onDecided(x -> {
            throw new org.kendar.llm.harness.audit.AuditWriteException("not written");
        });
        var d = a.await("c1", "tool", "bash", "", null, p -> a.resolve("c1", p.id(), true, null, true, false),
                () -> false);
        assertFalse(d.approved());
        assertFalse(d.remember());
    }
}
