package org.kendar.llm.workflows;

import java.time.Duration;

/**
 * The processes that share one run store. A run records the node that walks it; after a crash the node finds its own
 * runs again (node ids are stable across restarts), and the runs of a node that is no longer alive are taken by one
 * other node. {@link #SINGLE} is the default: one process, no other node.
 */
public interface RunNodes {

    /** This process; never null. */
    String nodeId();

    /** Whether another node is alive (it may be walking its runs); when unsure, true. */
    boolean alive(String node);

    /**
     * Runs {@code task} on one node per {@code hold}.
     *
     * @return whether the task ran here
     */
    boolean runAsLeader(String job, Duration hold, Runnable task);

    /** One process: no other node is ever alive, and this one always leads. */
    RunNodes SINGLE = new RunNodes() {
        @Override
        public String nodeId() {
            return "local";
        }

        @Override
        public boolean alive(String node) {
            return false;
        }

        @Override
        public boolean runAsLeader(String job, Duration hold, Runnable task) {
            task.run();
            return true;
        }
    };
}
