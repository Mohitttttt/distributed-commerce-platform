package com.dcp.inventory.domain;

/**
 * Reservation state machine (PROJECT_SPEC.md §5.4). Transitions are the only way to change a
 * status; an invalid one throws {@link IllegalStateException}.
 *
 * <pre>
 * [*] → RESERVED | FAILED | RELEASED (tombstone)
 * RESERVED → COMMITTED | RELEASED | EXPIRED
 * COMMITTED → RESTOCKED
 * FAILED, RELEASED, EXPIRED, RESTOCKED are final
 * </pre>
 */
public enum ReservationStatus {
    RESERVED, FAILED, RELEASED, COMMITTED, EXPIRED, RESTOCKED;

    public ReservationStatus commit() {
        return to(COMMITTED, this == RESERVED);
    }

    public ReservationStatus release() {
        return to(RELEASED, this == RESERVED);
    }

    public ReservationStatus expire() {
        return to(EXPIRED, this == RESERVED);
    }

    public ReservationStatus restock() {
        return to(RESTOCKED, this == COMMITTED);
    }

    public boolean isFinal() {
        return this == FAILED || this == RELEASED || this == EXPIRED || this == RESTOCKED;
    }

    /** Release is a successful no-op on these states (§4.4); it never applies to COMMITTED. */
    public boolean releaseIsNoOp() {
        return isFinal();
    }

    private ReservationStatus to(ReservationStatus target, boolean allowed) {
        if (!allowed) {
            throw new IllegalStateException("Reservation cannot go from " + this + " to " + target);
        }
        return target;
    }
}
