package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The run levels of harness-bench: every task of the catalog is in one level or left out ({@link Task#leftOut()}).
 * <ul>
 *     <li>{@code base}: Software Engineering tasks with no hook and no own Dockerfile;</li>
 *     <li>{@code lev1}: the same kind of task in every other domain;</li>
 *     <li>{@code lev2}: tasks with a hook, an own Dockerfile or both.</li>
 * </ul>
 * A run names one or more levels; their tasks run together as one list sorted by id.
 */
public final class Levels {

    public static final String BASE = "base";
    public static final String LEV1 = "lev1";
    public static final String LEV2 = "lev2";
    /** Every level, in their order. */
    public static final List<String> ALL = List.of(BASE, LEV1, LEV2);
    /** The levels this runner can run. */
    public static final List<String> RUNNABLE = List.of(BASE, LEV1);
    /** The domain of {@code base}. */
    public static final String BASE_DOMAIN = "Software Engineering";

    private Levels() {
    }

    /**
     * The requested levels in their order, without repeats; {@code all} stands for every level, nothing for {@code base}.
     *
     * @throws IllegalArgumentException an unknown level, or a level not runnable yet
     */
    public static List<String> of(List<String> given) {
        Set<String> want = new LinkedHashSet<>();
        for (String g : given == null ? List.<String>of() : given) {
            String v = g.strip();
            if (v.isEmpty()) {
                continue;
            }
            if ("all".equals(v)) {
                want.addAll(ALL);
            } else if (ALL.contains(v)) {
                want.add(v);
            } else {
                throw new IllegalArgumentException("unknown level '" + v + "' (choose from " + String.join(", ", ALL) + ", all)");
            }
        }
        if (want.isEmpty()) {
            return List.of(BASE);
        }
        List<String> out = ALL.stream().filter(want::contains).toList();
        List<String> blocked = out.stream().filter(l -> !RUNNABLE.contains(l)).toList();
        if (!blocked.isEmpty()) {
            throw new IllegalArgumentException("level " + String.join(", ", blocked)
                    + " is not runnable yet (tasks with a hook or their own Dockerfile need the per-task images and the hook helper)");
        }
        return out;
    }

    /** {@code base + lev1}. */
    public static String label(List<String> levels) {
        return String.join(" + ", levels);
    }

    /** The {@code levels} array of a run spec; {@code base} without one (runs from before the levels). */
    public static List<String> ofSpec(JsonNode spec) {
        List<String> out = new ArrayList<>();
        spec.path("levels").forEach(x -> out.add(x.asText()));
        return out.isEmpty() ? List.of(BASE) : List.copyOf(out);
    }
}
