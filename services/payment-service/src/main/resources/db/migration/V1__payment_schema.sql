-- Payment schema (PROJECT_SPEC.md §4.6, §5.3, §6.3, §6.8.3.1, §8). Locks are always taken in the
-- order payment_order_fence -> payment -> refund_attempt, so command handlers, the refund completer
-- and the authorization sweeper cannot deadlock (ADR-0008).

-- Durable per-order command epoch (§4.6), created only by FenceOrder. Every payment command locks
-- this row first and must carry its accepted generation.
CREATE TABLE payment_order_fence (
    order_id                  uuid PRIMARY KEY,
    accepted_generation       bigint      NOT NULL CHECK (accepted_generation >= 1),
    last_control_operation_id uuid        NOT NULL,
    fence_saga_id             uuid,
    fence_case_id             uuid,
    fence_step                varchar(40) NOT NULL,
    version                   bigint      NOT NULL DEFAULT 0,
    created_at                timestamptz NOT NULL DEFAULT now(),
    updated_at                timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT payment_order_fence_one_owner CHECK ((fence_saga_id IS NULL) <> (fence_case_id IS NULL))
);

-- One payment per order (§5.3). A VOIDED tombstone (no amount) is written by VoidPayment for an
-- unknown order, so a late AuthorizePayment is declined with ORDER_VOIDED.
CREATE TABLE payment (
    id                       uuid PRIMARY KEY,
    order_id                 uuid           NOT NULL UNIQUE,
    customer_id              uuid,
    amount                   numeric(19, 2) CHECK (amount > 0),
    currency                 char(3),
    status                   varchar(16)    NOT NULL CHECK (status IN ('AUTHORIZED', 'DECLINED', 'VOIDED',
                                 'EXPIRED', 'CAPTURED', 'REFUND_PENDING', 'REFUND_FAILED', 'REFUNDED')),
    failure_reason           varchar(40),
    authorization_expires_at timestamptz,
    accepted_generation      bigint         NOT NULL CHECK (accepted_generation >= 1),
    created_at               timestamptz    NOT NULL DEFAULT now(),
    updated_at               timestamptz    NOT NULL DEFAULT now(),
    version                  bigint         NOT NULL DEFAULT 0,
    CONSTRAINT payment_amount_with_currency CHECK ((amount IS NULL) = (currency IS NULL)),
    -- Only a void tombstone or a decline may lack an amount; funds states always have one.
    CONSTRAINT payment_funds_have_amount CHECK (status IN ('VOIDED', 'DECLINED') OR amount IS NOT NULL),
    CONSTRAINT payment_authorization_window CHECK (status <> 'AUTHORIZED' OR authorization_expires_at IS NOT NULL)
);

CREATE INDEX payment_authorization_due ON payment (authorization_expires_at) WHERE status = 'AUTHORIZED';

-- Refund attempts (§5.3): one durable attempt per refundAttemptId; a PENDING attempt is resumed, never
-- replaced. The saga identity of the command that started it keys the receipt written on completion.
CREATE TABLE refund_attempt (
    id              uuid PRIMARY KEY,
    payment_id      uuid           NOT NULL REFERENCES payment (id),
    order_id        uuid           NOT NULL,
    amount          numeric(19, 2) NOT NULL CHECK (amount > 0),
    status          varchar(16)    NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    failure_reason  varchar(40),
    saga_generation bigint         NOT NULL,
    saga_id         uuid           NOT NULL,
    step            varchar(40)    NOT NULL,
    operation_key   varchar(200)   NOT NULL,
    complete_after  timestamptz    NOT NULL,
    created_at      timestamptz    NOT NULL DEFAULT now(),
    completed_at    timestamptz,
    CONSTRAINT refund_attempt_final CHECK ((status = 'PENDING') = (completed_at IS NULL))
);

-- At most one attempt in flight per payment: a retry while PENDING reattaches to it (§6.8.5).
CREATE UNIQUE INDEX refund_attempt_one_pending ON refund_attempt (payment_id) WHERE status = 'PENDING';
CREATE INDEX refund_attempt_due ON refund_attempt (complete_after) WHERE status = 'PENDING';

-- Audit trail of every payment operation (§4.6), append-only.
CREATE TABLE payment_operation (
    id                uuid PRIMARY KEY,
    payment_id        uuid        NOT NULL REFERENCES payment (id),
    type              varchar(16) NOT NULL CHECK (type IN ('AUTHORIZE', 'DECLINE', 'CAPTURE', 'CAPTURE_FAIL',
                          'VOID', 'TOMBSTONE', 'EXPIRE', 'REFUND_START', 'REFUND_ADOPT', 'REFUND', 'REFUND_FAIL')),
    refund_attempt_id uuid,
    saga_generation   bigint      NOT NULL,
    outcome           varchar(40) NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX payment_operation_payment ON payment_operation (payment_id, created_at);

-- Immutable command receipts (§6.8.3.1), committed with the effect and the reply outbox row. The
-- recorded reply is re-emitted verbatim when the same operation is re-issued.
CREATE TABLE participant_operation_receipt (
    id                  uuid PRIMARY KEY,
    order_id            uuid         NOT NULL,
    saga_generation     bigint       NOT NULL,
    saga_id             uuid,
    step                varchar(40)  NOT NULL,
    operation_key       varchar(200) NOT NULL,
    command_type        varchar(40)  NOT NULL,
    outcome             varchar(60)  NOT NULL,
    reason              varchar(40),
    resulting_state     varchar(16),
    participant_version bigint       NOT NULL,
    reply_type          varchar(60),
    reply_payload       jsonb,
    completed_at        timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT receipt_operation UNIQUE NULLS NOT DISTINCT (order_id, saga_generation, saga_id, step,
                                                             operation_key, command_type),
    CONSTRAINT receipt_reply_complete CHECK ((reply_type IS NULL) = (reply_payload IS NULL))
);

CREATE INDEX receipt_order ON participant_operation_receipt (order_id, completed_at);

CREATE FUNCTION reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END;
$$;

CREATE TRIGGER payment_operation_append_only BEFORE UPDATE OR DELETE ON payment_operation
    FOR EACH ROW EXECUTE FUNCTION reject_change();
CREATE TRIGGER receipt_append_only BEFORE UPDATE OR DELETE ON participant_operation_receipt
    FOR EACH ROW EXECUTE FUNCTION reject_change();

-- Reference DDL for consumer deduplication (PROJECT_SPEC.md §8.2). Each consuming service copies
-- it verbatim into its own Flyway migration. The row is inserted in the same transaction as the
-- business effect: a duplicate insert means the message was already processed.
CREATE TABLE processed_message (
    consumer     varchar(100) NOT NULL,
    message_id   uuid         NOT NULL,
    message_type varchar(100) NOT NULL,
    processed_at timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, message_id)
);

CREATE INDEX processed_message_processed_at ON processed_message (processed_at);

-- Reference DDL for the transactional outbox (PROJECT_SPEC.md §7.3, ADR-0005). Every publishing
-- service copies this block verbatim into its own Flyway migration; OutboxSchemaTest checks that
-- each copy matches. seq gives the per-aggregate publication order. All deadlines use now().
CREATE TABLE outbox_message (
    id               uuid         PRIMARY KEY,
    seq              bigint       GENERATED ALWAYS AS IDENTITY UNIQUE,
    aggregate_type   varchar(64)  NOT NULL,
    aggregate_id     varchar(64)  NOT NULL,
    message_type     varchar(64)  NOT NULL,
    exchange         varchar(64)  NOT NULL,
    routing_key      varchar(128) NOT NULL,
    payload          jsonb        NOT NULL,
    headers          jsonb        NOT NULL DEFAULT '{}'::jsonb,
    created_at       timestamptz  NOT NULL DEFAULT now(),
    published_at     timestamptz,
    attempts         integer      NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    last_error       varchar(1000),
    claim_token      uuid,
    claimed_by       varchar(128),
    claim_expires_at timestamptz,
    next_attempt_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT outbox_claim_complete CHECK (
        (claim_token IS NULL AND claimed_by IS NULL AND claim_expires_at IS NULL)
        OR (claim_token IS NOT NULL AND claimed_by IS NOT NULL AND claim_expires_at IS NOT NULL)),
    CONSTRAINT outbox_published_unclaimed CHECK (published_at IS NULL OR claim_token IS NULL)
);
CREATE INDEX outbox_message_pending ON outbox_message (seq) WHERE published_at IS NULL;
CREATE INDEX outbox_message_aggregate_pending
    ON outbox_message (aggregate_type, aggregate_id, seq) WHERE published_at IS NULL;
CREATE INDEX outbox_message_published ON outbox_message (published_at) WHERE published_at IS NOT NULL;
