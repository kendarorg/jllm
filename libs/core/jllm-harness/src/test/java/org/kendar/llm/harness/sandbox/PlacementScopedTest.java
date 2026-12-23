package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * {@link Placement#scoped}: two installations sharing one Docker host never collide on a chat or user id the other
 * happens to reuse (finding: "two JLLM installations can't safely share a Docker host").
 */
class PlacementScopedTest {

    @Test
    void theSameIdFromTwoInstallationsNeverProducesTheSameName() {
        assertNotEquals(Placement.scoped("prod", "42"), Placement.scoped("staging", "42"),
                "the same chat/user id from two installations must not collide");
    }

    @Test
    void readableWhenTheCombinationIsItselfADockerNamePart() {
        assertEquals("prod-42", Placement.scoped("prod", "42"));
    }

    @Test
    void hashedWhenTheCombinationWouldNotBeAValidDockerNamePart() {
        String scoped = Placement.scoped("prod", "a b@c");
        assertEquals(16, scoped.length());
        assertNotEquals("prod-a b@c", scoped);
    }

    @Test
    void deterministicForTheSameInstallationAndId() {
        assertEquals(Placement.scoped("prod", "a b@c"), Placement.scoped("prod", "a b@c"));
    }

    @Test
    void theInstallationCannotBeStrippedBackOffToRecoverACollisionOnceHashed() {
        // "prod" + "1" and "pro" + "d1" must not hash to the same thing just because the concatenation matches
        assertNotEquals(Placement.scoped("prod", "1 x"), Placement.scoped("pro", "d1 x"));
    }
}
