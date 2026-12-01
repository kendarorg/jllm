package org.kendar.llm.harness.workflows;

import org.kendar.llm.harness.auth.FlowToolSwitches;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where the tools a user switched off for a flow are kept ({@link FlowToolSwitches}). The web host publishes one over its
 * user repository, so the lists follow the configured user store; without one the workflows plugin keeps them in a file
 * beside its flows. A flow key is {@code <scope>/<flow name>}.
 */
public interface FlowToolSwitchService {

    /** The patterns switched off by {@code user} for the flow; empty when none or the user is unknown. */
    List<String> disabled(String user, String flowKey);

    /**
     * Replaces the user's list for the flow; an empty list removes it.
     *
     * @throws IllegalArgumentException on a bad key or pattern, or too many entries
     */
    void setDisabled(String user, String flowKey, List<String> patterns);

    /** The flow is gone: drops its entry of {@code user}, or of every user when {@code user} is null. */
    void forget(String user, String flowKey);

    /** Nothing is ever switched off; nothing can be set. */
    FlowToolSwitchService NONE = new FlowToolSwitchService() {
        @Override
        public List<String> disabled(String user, String flowKey) {
            return List.of();
        }

        @Override
        public void setDisabled(String user, String flowKey, List<String> patterns) {
            throw new IllegalStateException("No store for the tool switches of flows is available");
        }

        @Override
        public void forget(String user, String flowKey) {
        }
    };

    /** Volatile service for tests. */
    final class Memory implements FlowToolSwitchService {
        private static final String SEP = "|";
        private final Map<String, List<String>> data = new ConcurrentHashMap<>();

        @Override
        public List<String> disabled(String user, String flowKey) {
            return data.getOrDefault(user + SEP + flowKey, List.of());
        }

        @Override
        public void setDisabled(String user, String flowKey, List<String> patterns) {
            FlowToolSwitches.checkKey(flowKey);
            List<String> l = FlowToolSwitches.check(patterns);
            if (l.isEmpty()) data.remove(user + SEP + flowKey);
            else data.put(user + SEP + flowKey, l);
        }

        @Override
        public void forget(String user, String flowKey) {
            if (user != null) data.remove(user + SEP + flowKey);
            else data.keySet().removeIf(k -> k.endsWith(SEP + flowKey));
        }
    }
}
