-- Phase 5: reconciliation, refund succession and operator actions (PROJECT_SPEC.md §6.8, §6.9).

-- §6.8.3.1: a step outcome reconstructed from a participant operation receipt records where it came
-- from and which receipt proved it. OBSERVED marks steps seeded from post-fence snapshots (§6.8.8).
ALTER TABLE saga_step
    ADD COLUMN outcome_source  varchar(16) NOT NULL DEFAULT 'REPLY'
        CHECK (outcome_source IN ('REPLY', 'RECONCILIATION', 'OBSERVED')),
    ADD COLUMN receipt_id      uuid,
    ADD COLUMN receipt_version bigint;

-- Step statuses SUCCEEDED, FAILED and NOT_REQUIRED stay final, with one audited exception (§6.8.5
-- RETRY_REFUND): a FAILED REFUND_PAYMENT is re-armed with a fresh refundAttemptId (a new operation
-- key). The failed attempt is kept in reconciliation_case_event.
CREATE OR REPLACE FUNCTION saga_step_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status IN ('SUCCEEDED', 'FAILED', 'NOT_REQUIRED') AND NEW.status <> OLD.status THEN
        IF OLD.step = 'REFUND_PAYMENT' AND OLD.status = 'FAILED' AND NEW.status = 'PENDING'
            AND NEW.operation_key <> OLD.operation_key THEN
            RETURN NEW;
        END IF;
        RAISE EXCEPTION 'saga_step %/% : status % is final', OLD.saga_id, OLD.step, OLD.status;
    END IF;
    RETURN NEW;
END;
$$;

-- Fence-only CLOSE (§6.2.6): which participants acknowledged the case's generation.
ALTER TABLE reconciliation_case
    ADD CONSTRAINT case_fence_status CHECK (fence_inventory_status IS NULL
        OR fence_inventory_status IN ('PENDING', 'ACKNOWLEDGED', 'REJECTED')),
    ADD CONSTRAINT case_fence_payment_status CHECK (fence_payment_status IS NULL
        OR fence_payment_status IN ('PENDING', 'ACKNOWLEDGED', 'REJECTED'));
CREATE INDEX reconciliation_case_due ON reconciliation_case (next_attempt_at) WHERE status = 'OPEN';
CREATE INDEX reconciliation_case_claim ON reconciliation_case (claim_expires_at) WHERE status = 'CLAIMED';
CREATE INDEX reconciliation_case_fence_due ON reconciliation_case (fence_deadline_at)
    WHERE status <> 'RESOLVED' AND control_operation_id IS NOT NULL;

-- Operator actions (§6.8.5): ADMIN, Idempotency-Key, mandatory note. A repeated key replays the
-- recorded response; the record is the audit trail together with reconciliation_case_event.
CREATE TABLE operator_action (
    actor_id        uuid          NOT NULL,
    idempotency_key uuid          NOT NULL,
    case_id         uuid          NOT NULL REFERENCES reconciliation_case (id),
    action          varchar(32)   NOT NULL CHECK (action IN ('RETRY', 'RETRY_REFUND', 'HANDOFF_TO_CANCELLATION',
                        'QUARANTINE_SAGA', 'ASSIGN_INTENT', 'CLOSE')),
    note            varchar(1000) NOT NULL CHECK (length(btrim(note)) > 0),
    response_code   integer       NOT NULL,
    response_body   text          NOT NULL,
    created_at      timestamptz   NOT NULL DEFAULT now(),
    PRIMARY KEY (actor_id, idempotency_key)
);
CREATE TRIGGER operator_action_append_only BEFORE UPDATE OR DELETE ON operator_action
    FOR EACH ROW EXECUTE FUNCTION reject_change();

-- Invariant sweep (§6.8.6): when each final order was last checked against its participants.
ALTER TABLE orders ADD COLUMN invariant_checked_at timestamptz;
CREATE INDEX orders_final_unchecked ON orders (invariant_checked_at NULLS FIRST)
    WHERE status IN ('CONFIRMED', 'REJECTED', 'CANCELLED', 'REFUNDED');
