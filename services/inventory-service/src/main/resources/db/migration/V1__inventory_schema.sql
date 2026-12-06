-- Inventory schema (PROJECT_SPEC.md §4.4, §5.4, §6.3, §6.8.3.1, §8). Locks are always taken in the
-- order order_fence -> reservation -> stock_item (by SKU), so command handlers, the lease sweeper
-- and adjustments cannot deadlock (ADR-0006).

CREATE TABLE stock_item (
    sku        varchar(64) PRIMARY KEY,
    product_id uuid,
    on_hand    integer     NOT NULL DEFAULT 0,
    reserved   integer     NOT NULL DEFAULT 0,
    version    bigint      NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT stock_item_on_hand_non_negative CHECK (on_hand >= 0),
    CONSTRAINT stock_item_reserved_non_negative CHECK (reserved >= 0),
    CONSTRAINT stock_item_reserved_within_on_hand CHECK (reserved <= on_hand)
);

-- Durable per-order command epoch. Created only by FenceOrder; never deleted (§6.3).
CREATE TABLE order_fence (
    order_id                  uuid PRIMARY KEY,
    accepted_generation       bigint      NOT NULL CHECK (accepted_generation >= 1),
    last_control_operation_id uuid        NOT NULL,
    fence_saga_id             uuid,
    fence_case_id             uuid,
    fence_step                varchar(40) NOT NULL,
    version                   bigint      NOT NULL DEFAULT 0,
    created_at                timestamptz NOT NULL DEFAULT now(),
    updated_at                timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT order_fence_one_owner CHECK ((fence_saga_id IS NULL) <> (fence_case_id IS NULL))
);

CREATE TABLE reservation (
    id                  uuid PRIMARY KEY,
    order_id            uuid        NOT NULL UNIQUE,
    status              varchar(16) NOT NULL,
    created_generation  bigint      NOT NULL,
    accepted_generation bigint      NOT NULL,
    lease_expires_at    timestamptz,
    failure_reason      varchar(40),
    version             bigint      NOT NULL DEFAULT 0,
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT reservation_status CHECK (status IN ('RESERVED', 'FAILED', 'RELEASED', 'COMMITTED', 'EXPIRED',
                                                    'RESTOCKED')),
    CONSTRAINT reservation_reserved_has_lease CHECK (status <> 'RESERVED' OR lease_expires_at IS NOT NULL),
    CONSTRAINT reservation_failed_has_reason CHECK ((status = 'FAILED') = (failure_reason IS NOT NULL))
);

CREATE INDEX reservation_due_for_expiry ON reservation (lease_expires_at) WHERE status = 'RESERVED';

CREATE TABLE reservation_line (
    reservation_id uuid        NOT NULL REFERENCES reservation (id),
    sku            varchar(64) NOT NULL,
    quantity       integer     NOT NULL CHECK (quantity > 0),
    available      integer,
    failure_reason varchar(40),
    PRIMARY KEY (reservation_id, sku)
);

-- Append-only audit ledger of every stock change.
CREATE TABLE stock_movement (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sku            varchar(64) NOT NULL,
    kind           varchar(16) NOT NULL CHECK (kind IN ('RESERVE', 'RELEASE', 'EXPIRE', 'COMMIT', 'RESTOCK',
                                                        'ADJUSTMENT')),
    on_hand_delta  integer     NOT NULL,
    reserved_delta integer     NOT NULL,
    order_id       uuid,
    reservation_id uuid,
    reason         varchar(200),
    created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX stock_movement_sku ON stock_movement (sku, id);
CREATE INDEX stock_movement_reservation ON stock_movement (reservation_id) WHERE reservation_id IS NOT NULL;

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

CREATE TRIGGER stock_movement_append_only BEFORE UPDATE OR DELETE ON stock_movement
    FOR EACH ROW EXECUTE FUNCTION reject_change();
CREATE TRIGGER receipt_append_only BEFORE UPDATE OR DELETE ON participant_operation_receipt
    FOR EACH ROW EXECUTE FUNCTION reject_change();

-- API idempotency for adjustments (§8.1).
CREATE TABLE idempotency_record (
    user_id       varchar(100) NOT NULL,
    key           uuid         NOT NULL,
    request_hash  varchar(64)  NOT NULL,
    status        varchar(16)  NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    response_code integer,
    response_body text,
    created_at    timestamptz  NOT NULL DEFAULT now(),
    expires_at    timestamptz  NOT NULL,
    PRIMARY KEY (user_id, key)
);

CREATE INDEX idempotency_record_expires_at ON idempotency_record (expires_at);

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
