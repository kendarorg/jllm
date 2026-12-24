package org.kendar.llm.web.commons;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.harness.settings.FileSettingsSink;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two nodes over one settings store (two sinks of one file, as two nodes over one SQL database): a change on one node
 * reaches the kill switches, the maintenance state and the change listeners of the other at once, without a poll.
 */
class ClusterSettingsTest {

    @TempDir
    Path dir;

    @Test
    void aChangeOnOneNodeReachesTheOther() {
        org.kendar.llm.cluster.SharedTestBackend shared = new org.kendar.llm.cluster.SharedTestBackend();
        Cluster ca = shared.node("a");
        Cluster cb = shared.node("b");
        var sinkA = new FileSettingsSink(dir.resolve("s.json"));
        var sinkB = new FileSettingsSink(dir.resolve("s.json"));
        RunsSwitch runsA = new RunsSwitch(sinkA);
        RunsSwitch runsB = new RunsSwitch(sinkB);
        DisabledUsers usersA = new DisabledUsers(sinkA);
        DisabledUsers usersB = new DisabledUsers(sinkB);
        MaintenanceState maintA = new MaintenanceState(sinkA);
        MaintenanceState maintB = new MaintenanceState(sinkB);
        AtomicInteger changesB = new AtomicInteger();
        sinkB.onChange(s -> changesB.incrementAndGet());
        try (var a = ClusterSettings.bind(sinkA, ca); var b = ClusterSettings.bind(sinkB, cb)) {
            runsA.disable("cost spike", "admin");
            assertTrue(runsB.disabled(), "the switch moved on the other node");
            assertEquals("cost spike", runsB.view().message());

            usersA.disable("rita", "admin", "abuse");
            assertTrue(usersB.isDisabled("rita"));
            usersA.enable("rita");
            assertFalse(usersB.isDisabled("rita"));

            maintA.enter("restore");
            assertTrue(maintB.active());
            maintA.leave();
            assertFalse(maintB.active());

            sinkB.put("custom", JsonNodeFactory.instance.textNode("x"));
            assertTrue(sinkA.get("custom").isPresent(), "and back");
            assertTrue(changesB.get() > 0);
            runsB.enable();
            assertFalse(runsA.disabled());
        }
    }

    @Test
    void withoutTheBindingTheOtherNodeWaitsForItsPoll() {
        var sinkA = new FileSettingsSink(dir.resolve("p.json"));
        var sinkB = new FileSettingsSink(dir.resolve("p.json"));
        RunsSwitch runsA = new RunsSwitch(sinkA);
        RunsSwitch runsB = new RunsSwitch(sinkB);
        runsA.disable(null, "admin");
        assertFalse(runsB.disabled());
        runsB.refresh();
        assertTrue(runsB.disabled());
    }

    @Test
    void aSignalThatCannotBeSentDoesNotFailTheWrite() {
        var sink = new FileSettingsSink(dir.resolve("d.json"));
        Cluster memory = Cluster.memory();
        Cluster noPublish = new Cluster("n", "test", memory.expiring(), memory.counters(), memory.locks(), memory.events(),
                new org.kendar.llm.cluster.ClusterSignals() {
                    @Override
                    public void publish(String topic, String payload) {
                        throw new org.kendar.llm.cluster.ClusterUnavailableException("down", null);
                    }

                    @Override
                    public org.kendar.llm.cluster.Subscription subscribe(String topic,
                            java.util.function.Consumer<Signal> listener) {
                        return () -> { };
                    }
                }, null, null, null);
        try (var s = ClusterSettings.bind(sink, noPublish)) {
            RunsSwitch runs = new RunsSwitch(sink);
            runs.disable("x", "admin");
            assertTrue(runs.disabled(), "stored; the other nodes' poll picks it up");
        }
    }
}
