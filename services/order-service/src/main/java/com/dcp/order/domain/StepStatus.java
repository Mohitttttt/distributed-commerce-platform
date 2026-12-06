package com.dcp.order.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Step progress (PROJECT_SPEC.md §6.2.5): {@code PENDING → IN_FLIGHT} (command issued),
 * {@code IN_FLIGHT → IN_FLIGHT} (re-issue), {@code IN_FLIGHT → SUCCEEDED | FAILED} (definitive reply),
 * {@code PENDING → NOT_REQUIRED} (derivation). The last three are final.
 */
public enum StepStatus {
    PENDING, IN_FLIGHT, SUCCEEDED, FAILED, NOT_REQUIRED;

    private static final Map<StepStatus, Set<StepStatus>> TRANSITIONS = Map.of(
            PENDING, EnumSet.of(IN_FLIGHT, NOT_REQUIRED),
            IN_FLIGHT, EnumSet.of(IN_FLIGHT, SUCCEEDED, FAILED));

    public boolean isFinal() {
        return this == SUCCEEDED || this == FAILED || this == NOT_REQUIRED;
    }

    /** @throws IllegalStateException for a transition not in §6.2.5 */
    public StepStatus transitionTo(StepStatus target) {
        if (!TRANSITIONS.getOrDefault(this, Set.of()).contains(target)) {
            throw new IllegalStateException("No step transition " + this + " -> " + target);
        }
        return target;
    }
}
