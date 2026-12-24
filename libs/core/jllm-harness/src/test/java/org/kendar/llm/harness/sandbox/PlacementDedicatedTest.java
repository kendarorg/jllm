package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.HarnessConfig;

import static org.junit.jupiter.api.Assertions.*;

/** The identity of the dedicated container of {@link ContainerExec} (no Docker needed). */
class PlacementDedicatedTest {

    @Test
    void placementOfTheDedicatedContainerSharesTheOwnerButNotTheIdentity() {
        HarnessConfig.Docker d = HarnessConfig.Docker.builder().image("sandbox:1").profile("hardened")
                .cleanup(new HarnessConfig.Cleanup(30, "backup-remove", 5, 1000, 2000, 0)).build();
        Placement user = new Placement(d, null, "u1", "jllm-web-user-u1", "jllm-u1", null, null, "u1", true, null);
        Placement js = user.dedicated("js:1");
        assertEquals("js:1", js.docker().image());
        assertEquals("sandbox:1", user.docker().image(), "the original is untouched");
        assertEquals("jllm-web-user-u1-js", js.name());
        assertEquals("u1", js.key(), "labels and sweeps go by the owner");
        assertEquals("u1#js", js.slotKey());
        assertEquals("u1", user.slotKey());
        assertNull(js.volume());
        assertTrue(js.userScope());
        assertEquals("js", js.slot());
        assertEquals(new HarnessConfig.Cleanup(30, "remove", 5, 0, 0, 0), js.docker().cleanup(),
                "idle: a plain removal, no backup, no workspace quota");
        assertEquals("hardened", js.docker().profile());
        assertTrue(js.noNetwork());
        assertEquals("chat-9#js", new Placement(d, null, "chat-9", "jllm-web-chat-9", null, null, null, "u1", false, null)
                .dedicated("js:1").slotKey());
    }
}
