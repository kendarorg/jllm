package org.kendar.llm.harness.identity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * What must go when a user goes: one place that knows the clean-up steps. A part that holds data of a user registers
 * a named step ({@link #register}); the admin delete API and the sweep that removes expired temporary users call
 * {@link #drop}, which runs every step. The sandbox registers one (containers, volumes, workspace tarballs and backup
 * records of the user); other parts (a LiteLLM key, login sessions) attach theirs the same way.
 *
 * <p>A step that fails does not stop the others: its failure is reported in the {@link Result}, and calling {@link #drop}
 * again retries every step (steps must be idempotent).
 */
public final class UserLifecycle {

    /** One clean-up step: gets the id of the user that goes. */
    private final Map<String, Consumer<String>> steps = new LinkedHashMap<>();

    /** Outcome of one drop: the steps that ran and those that failed with their error. */
    public record Result(List<String> done, Map<String, String> failed) {
        public boolean complete() {
            return failed.isEmpty();
        }
    }

    /**
     * Adds a step; a name already registered is replaced.
     *
     * @param name a short name, shown in the result and the logs ({@code sandbox}, {@code litellm-key}, ...)
     * @param step removes what the part holds of the user whose id it gets
     */
    public synchronized UserLifecycle register(String name, Consumer<String> step) {
        if (name == null || name.isBlank() || step == null) throw new IllegalArgumentException("a step needs a name and an action");
        steps.put(name, step);
        return this;
    }

    /** The names of the registered steps, in order. */
    public synchronized List<String> steps() {
        return List.copyOf(steps.keySet());
    }

    /**
     * Runs every step for the user.
     *
     * @param userId the user that is deleted or expired
     */
    public Result drop(String userId) {
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("no user to drop");
        Map<String, Consumer<String>> snapshot;
        synchronized (this) {
            snapshot = new LinkedHashMap<>(steps);
        }
        List<String> done = new ArrayList<>();
        Map<String, String> failed = new LinkedHashMap<>();
        for (var e : snapshot.entrySet()) {
            try {
                e.getValue().accept(userId);
                done.add(e.getKey());
            } catch (RuntimeException ex) { // boundary: one failing part must not leave the others undone
                failed.put(e.getKey(), String.valueOf(ex.getMessage() == null ? ex : ex.getMessage()));
            }
        }
        return new Result(List.copyOf(done), java.util.Collections.unmodifiableMap(failed));
    }
}
