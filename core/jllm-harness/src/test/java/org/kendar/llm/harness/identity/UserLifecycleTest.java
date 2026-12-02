package org.kendar.llm.harness.identity;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UserLifecycleTest {

    @Test
    void runsEveryStepInOrderWithTheUserId() {
        List<String> seen = new ArrayList<>();
        var l = new UserLifecycle().register("a", u -> seen.add("a:" + u)).register("b", u -> seen.add("b:" + u));
        var r = l.drop("rita");
        assertTrue(r.complete());
        assertEquals(List.of("a", "b"), r.done());
        assertEquals(List.of("a:rita", "b:rita"), seen);
        assertEquals(List.of("a", "b"), l.steps());
    }

    @Test
    void aFailingStepDoesNotStopTheOthersAndIsReported() {
        List<String> seen = new ArrayList<>();
        var l = new UserLifecycle().register("key", u -> { throw new IllegalStateException("down"); })
                .register("sandbox", seen::add);
        var r = l.drop("rita");
        assertFalse(r.complete());
        assertEquals(List.of("sandbox"), r.done());
        assertEquals("down", r.failed().get("key"));
        assertEquals(List.of("rita"), seen);
    }

    @Test
    void invalidInputIsRefused() {
        var l = new UserLifecycle();
        assertThrows(IllegalArgumentException.class, () -> l.register(" ", u -> { }));
        assertThrows(IllegalArgumentException.class, () -> l.drop(null));
        assertTrue(l.drop("x").complete(), "no step is a complete drop");
    }
}
