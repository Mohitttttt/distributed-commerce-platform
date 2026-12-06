package com.dcp.order.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Saga execution status (PROJECT_SPEC.md §6.2.4). {@code COMPLETED}, {@code HANDED_OFF} and
 * {@code QUARANTINED} are final; only a {@code PLACEMENT} saga can be handed off.
 */
public enum SagaStatus {
    RUNNING,
    SUSPENDED,
    COMPLETED,
    HANDED_OFF,
    QUARANTINED;

    private static final Map<SagaStatus, Set<SagaStatus>> TRANSITIONS = Map.of(
            RUNNING, EnumSet.of(COMPLETED, HANDED_OFF, SUSPENDED),
            SUSPENDED, EnumSet.of(RUNNING, COMPLETED, HANDED_OFF, QUARANTINED));

    public boolean isActive() {
        return this == RUNNING || this == SUSPENDED;
    }

    public boolean isFinal() {
        return !isActive();
    }

    /** @throws IllegalStateException for a transition not in §6.2.4 */
    public SagaStatus transitionTo(SagaStatus target, SagaType type) {
        if (!TRANSITIONS.getOrDefault(this, Set.of()).contains(target)) {
            throw new IllegalStateException("No saga transition " + this + " -> " + target);
        }
        if (target == HANDED_OFF && type != SagaType.PLACEMENT) {
            throw new IllegalStateException("Only a PLACEMENT saga can be handed off, not " + type);
        }
        return target;
    }
}
