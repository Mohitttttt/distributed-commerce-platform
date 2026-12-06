package com.dcp.order.domain;

/** Saga types and their persisted target outcome (PROJECT_SPEC.md §6.2.2). */
public enum SagaType {
    PLACEMENT("CONFIRMED"),
    CANCELLATION("CANCELLED"),
    REFUND("REFUNDED");

    private final String targetOutcome;

    SagaType(String targetOutcome) {
        this.targetOutcome = targetOutcome;
    }

    public String targetOutcome() {
        return targetOutcome;
    }
}
