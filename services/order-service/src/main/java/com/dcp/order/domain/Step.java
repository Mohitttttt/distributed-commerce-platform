package com.dcp.order.domain;

/**
 * The step catalogue (PROJECT_SPEC.md §6.2.5), the stage ({@code current_step}) each belongs to, and
 * the participant it addresses.
 */
public enum Step {
    FENCE_INVENTORY(Stage.FENCE_PARTICIPANTS, Participant.INVENTORY),
    FENCE_PAYMENT(Stage.FENCE_PARTICIPANTS, Participant.PAYMENT),
    RESERVE_INVENTORY(Stage.RESERVE_INVENTORY, Participant.INVENTORY),
    AUTHORIZE_PAYMENT(Stage.AUTHORIZE_PAYMENT, Participant.PAYMENT),
    COMMIT_INVENTORY(Stage.COMMIT_INVENTORY, Participant.INVENTORY),
    CAPTURE_PAYMENT(Stage.CAPTURE_PAYMENT, Participant.PAYMENT),
    RELEASE_INVENTORY(Stage.COMPENSATE, Participant.INVENTORY),
    RESTOCK_INVENTORY(Stage.COMPENSATE, Participant.INVENTORY),
    VOID_PAYMENT(Stage.COMPENSATE, Participant.PAYMENT),
    REFUND_PAYMENT(Stage.COMPENSATE, Participant.PAYMENT);

    public enum Stage {
        FENCE_PARTICIPANTS, RESERVE_INVENTORY, AUTHORIZE_PAYMENT, COMMIT_INVENTORY, CAPTURE_PAYMENT, COMPENSATE,
        REFUND_AND_RESTOCK, DONE
    }

    public enum Participant { INVENTORY, PAYMENT }

    private final Stage stage;
    private final Participant participant;

    Step(Stage stage, Participant participant) {
        this.stage = stage;
        this.participant = participant;
    }

    public Stage stage() {
        return stage;
    }

    public Participant participant() {
        return participant;
    }

    /** Forward placement steps whose outcome must be learned, never guessed (uncertainty rule, §6.1). */
    public boolean isPostCommit() {
        return this == COMMIT_INVENTORY || this == CAPTURE_PAYMENT;
    }

    public boolean isCompensation() {
        return stage == Stage.COMPENSATE;
    }

    public static Step fence(Participant participant) {
        return participant == Participant.INVENTORY ? FENCE_INVENTORY : FENCE_PAYMENT;
    }
}
