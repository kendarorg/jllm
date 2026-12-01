package org.kendar.llm.harness.run;

import org.kendar.llm.harness.util.Wildcard;

import java.util.ArrayList;
import java.util.List;

/**
 * The flow-scoped narrowing of the tools of one run, on top of the user's role: a tool is usable when it matches every
 * list of {@code allowed} (each list is one limit, a tool passes it when it matches any of its patterns) and matches
 * nothing of {@code disabled}. It can only narrow: the role's own tool filter, deny rules, hooks and approvals still
 * apply to what is left. Enforced where the role's filter is: when the tools are offered and again at dispatch, for the
 * run's sub-agents and for the calls a script makes.
 *
 * @param allowed  the limits of the flow (and of the flows above it): tool name patterns ({@code *} = any run of
 *                 characters, case-insensitive); empty = no limit; a limit that is an empty list allows nothing
 * @param disabled tool name patterns the user switched off for the flow; null = none
 */
public record ToolLimit(List<List<String>> allowed, List<String> disabled) {

    /** No narrowing. */
    public static final ToolLimit NONE = new ToolLimit(null, null);

    public ToolLimit {
        List<List<String>> a = new ArrayList<>();
        if (allowed != null) for (List<String> l : allowed) a.add(List.copyOf(l));
        allowed = List.copyOf(a);
        disabled = disabled == null ? List.of() : List.copyOf(disabled);
    }

    /** One limit {@code allowed} (null = none) and the switched-off patterns. */
    public static ToolLimit of(List<String> allowed, List<String> disabled) {
        return new ToolLimit(allowed == null ? List.of() : List.of(allowed), disabled);
    }

    /** Whether the tool may be used in the run. */
    public boolean allows(String toolName) {
        for (List<String> l : allowed) if (!Wildcard.matchesAny(l, toolName)) return false;
        return !Wildcard.matchesAny(disabled, toolName);
    }

    /** What both this and {@code other} let through. */
    public ToolLimit and(ToolLimit other) {
        List<List<String>> a = new ArrayList<>(allowed);
        a.addAll(other.allowed);
        List<String> d = new ArrayList<>(disabled);
        d.addAll(other.disabled);
        return new ToolLimit(a, d);
    }

    /** Whether this limit narrows nothing. */
    public boolean isNone() {
        return allowed.isEmpty() && disabled.isEmpty();
    }
}
