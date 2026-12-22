package org.kendar.llm.web.commons.admin;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.audit.AuditWriteException;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookResult;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AdminAuditTest {

    @Test
    void raisesTheEventAndFailsWhenAHookDeniesIt() {
        List<HookContext> seen = new ArrayList<>();
        AdminAudit.raise(c -> {
            seen.add(c);
            return HookResult.allow();
        }, "admin", "role.save", "dev", "scope");
        assertEquals("role.save", seen.get(0).input().path("action").asText());

        AuditWriteException e = assertThrows(AuditWriteException.class,
                () -> AdminAudit.raise(c -> HookResult.deny("not written"), "admin", "role.save", "dev", "scope"));
        assertTrue(e.getMessage().contains("role.save"), e.getMessage());
    }

    @Test
    void aFailingHookDoesNotBreakTheChange() {
        assertDoesNotThrow(() -> AdminAudit.raise(c -> {
            throw new IllegalStateException("boom");
        }, "admin", "role.save", "dev", null));
        assertDoesNotThrow(() -> AdminAudit.raise(null, "admin", "role.save", "dev", null));
    }
}
