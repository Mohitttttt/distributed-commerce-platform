package com.dcp.inventory.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * The fence protocol's decision for one {@code FenceOrder} (PROJECT_SPEC.md §6.2.5, §6.3). Pure:
 * the caller passes the order's current accepted generation (0 when no fence row exists) and the
 * last control operation, read under the fence-row lock.
 */
public record FenceDecision(Kind kind, String reason) {

    public enum Kind { ACCEPT, DUPLICATE, REJECT }

    public static final String GENERATION_MISMATCH = "GENERATION_MISMATCH";
    public static final String INVALID_GENERATION = "INVALID_GENERATION";
    public static final String OPERATION_MISMATCH = "OPERATION_MISMATCH";

    public static FenceDecision decide(long currentGeneration, UUID lastControlOperationId,
                                       long expectedPreviousGeneration, long newGeneration,
                                       UUID controlOperationId) {
        if (currentGeneration == newGeneration && newGeneration >= 1) {
            return Objects.equals(lastControlOperationId, controlOperationId)
                    ? new FenceDecision(Kind.DUPLICATE, null)
                    : new FenceDecision(Kind.REJECT, OPERATION_MISMATCH);
        }
        if (expectedPreviousGeneration < 0 || newGeneration != expectedPreviousGeneration + 1) {
            return new FenceDecision(Kind.REJECT, INVALID_GENERATION);
        }
        if (currentGeneration != expectedPreviousGeneration) {
            return new FenceDecision(Kind.REJECT, GENERATION_MISMATCH);
        }
        return new FenceDecision(Kind.ACCEPT, null);
    }
}
