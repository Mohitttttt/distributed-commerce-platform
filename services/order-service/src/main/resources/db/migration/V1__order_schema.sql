-- Order service schema (PROJECT_SPEC.md §4.5, §5.2, §6.2.3, §8). Three state concepts are kept
-- apart (§6.2.1): orders.status (business lifecycle), saga_instance.status (workflow execution) and
-- reconciliation_case.status (why automatic progress stopped). All deadlines are database time.

CREATE TABLE orders (
    id              uuid          PRIMARY KEY,
    customer_id     uuid          NOT NULL,
    status          varchar(32)   NOT NULL CHECK (status IN ('PENDING', 'INVENTORY_RESERVED', 'PAYMENT_AUTHORIZED',
                        'INVENTORY_COMMITTED', 'CONFIRMED', 'REJECTED', 'CANCELLING', 'CANCELLED', 'REFUND_PENDING',
                        'REFUNDED')),
    total_amount    numeric(19,4) NOT NULL CHECK (total_amount >= 0),
    currency        char(3)       NOT NULL,
    -- The authoritative per-order command epoch (§6.2.3).
    saga_generation bigint        NOT NULL CHECK (saga_generation >= 1),
    created_at      timestamptz   NOT NULL DEFAULT now(),
    updated_at      timestamptz   NOT NULL DEFAULT now(),
    version         bigint        NOT NULL DEFAULT 0
);
CREATE INDEX orders_customer ON orders (customer_id, created_at DESC, id);

CREATE TABLE order_line (
    order_id            uuid          NOT NULL REFERENCES orders (id),
    line_no             integer       NOT NULL CHECK (line_no >= 1),
    product_id          uuid          NOT NULL,
    sku                 varchar(64)   NOT NULL,
    name_snapshot       varchar(200)  NOT NULL,
    unit_price_snapshot numeric(19,4) NOT NULL CHECK (unit_price_snapshot >= 0),
    quantity            integer       NOT NULL CHECK (quantity BETWEEN 1 AND 100),
    PRIMARY KEY (order_id, line_no),
    UNIQUE (order_id, product_id)
);

CREATE FUNCTION reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END;
$$;

-- Every command-epoch increment, including the initial 0 -> 1 (§6.2.3).
CREATE TABLE order_generation_event (
    order_id            uuid         NOT NULL REFERENCES orders (id),
    previous_generation bigint       NOT NULL CHECK (previous_generation >= 0),
    new_generation      bigint       NOT NULL,
    reason              varchar(48)  NOT NULL,
    actor               varchar(100) NOT NULL,
    case_id             uuid,
    predecessor_saga_id uuid,
    successor_saga_id   uuid,
    created_at          timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (order_id, new_generation),
    CONSTRAINT generation_increments_by_one CHECK (new_generation = previous_generation + 1)
);
CREATE TRIGGER order_generation_event_append_only BEFORE UPDATE OR DELETE ON order_generation_event
    FOR EACH ROW EXECUTE FUNCTION reject_change();

CREATE TABLE saga_instance (
    id                  uuid        PRIMARY KEY,
    order_id            uuid        NOT NULL REFERENCES orders (id),
    saga_generation     bigint      NOT NULL CHECK (saga_generation >= 1),
    saga_type           varchar(16) NOT NULL CHECK (saga_type IN ('PLACEMENT', 'CANCELLATION', 'REFUND')),
    trigger             varchar(32) NOT NULL,
    target_outcome      varchar(16) NOT NULL,
    predecessor_saga_id uuid        REFERENCES saga_instance (id),
    status              varchar(16) NOT NULL CHECK (status IN ('RUNNING', 'SUSPENDED', 'COMPLETED', 'HANDED_OFF',
                            'QUARANTINED')),
    lease_expires_at    timestamptz,
    current_step        varchar(24) NOT NULL CHECK (current_step IN ('FENCE_PARTICIPANTS', 'RESERVE_INVENTORY',
                            'AUTHORIZE_PAYMENT', 'COMMIT_INVENTORY', 'CAPTURE_PAYMENT', 'COMPENSATE',
                            'REFUND_AND_RESTOCK', 'DONE')),
    final_outcome       varchar(16) CHECK (final_outcome IN ('CONFIRMED', 'REJECTED', 'CANCELLED', 'REFUNDED')),
    window_deadline_at  timestamptz,
    started_at          timestamptz NOT NULL DEFAULT now(),
    ended_at            timestamptz,
    version             bigint      NOT NULL DEFAULT 0,
    UNIQUE (order_id, saga_generation),
    CONSTRAINT saga_target_matches_type CHECK ((saga_type, target_outcome) IN (('PLACEMENT', 'CONFIRMED'),
        ('CANCELLATION', 'CANCELLED'), ('REFUND', 'REFUNDED'))),
    CONSTRAINT saga_completed_has_outcome CHECK ((status = 'COMPLETED') = (final_outcome IS NOT NULL)),
    CONSTRAINT saga_handed_off_is_placement CHECK (status <> 'HANDED_OFF' OR saga_type = 'PLACEMENT'),
    CONSTRAINT saga_lease_is_placement CHECK ((saga_type = 'PLACEMENT') = (lease_expires_at IS NOT NULL)),
    -- Allowed succession (§6.2.2): the trigger must belong to the saga type.
    CONSTRAINT saga_trigger_matches_type CHECK (
        (saga_type = 'PLACEMENT' AND trigger = 'ORDER_PLACED' AND predecessor_saga_id IS NULL)
        OR (saga_type = 'CANCELLATION' AND predecessor_saga_id IS NOT NULL AND trigger IN ('CUSTOMER_CANCEL',
            'PRE_COMMIT_DEADLINE', 'RESERVE_ATTEMPTS_EXHAUSTED', 'RESERVATION_EXPIRED', 'PAYMENT_DECLINED',
            'AUTHORIZE_ATTEMPTS_EXHAUSTED', 'COMMIT_FAILED', 'INSUFFICIENT_LEASE', 'CAPTURE_FAILED',
            'RECONCILIATION_DECISION', 'OPERATOR_HANDOFF', 'INVARIANT_REPAIR', 'OPERATOR_ASSIGNED'))
        OR (saga_type = 'REFUND' AND trigger IN ('ADMIN_REFUND', 'INVARIANT_REPAIR', 'OPERATOR_ASSIGNED')))
);
-- I6: at most one active saga per order.
CREATE UNIQUE INDEX saga_one_active_per_order ON saga_instance (order_id) WHERE status IN ('RUNNING', 'SUSPENDED');
CREATE INDEX saga_running_window ON saga_instance (window_deadline_at) WHERE status = 'RUNNING';

-- Immutable intent columns and final statuses (§6.2.3).
CREATE FUNCTION saga_instance_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.id <> OLD.id OR NEW.order_id <> OLD.order_id OR NEW.saga_generation <> OLD.saga_generation
        OR NEW.saga_type <> OLD.saga_type OR NEW.trigger <> OLD.trigger OR NEW.target_outcome <> OLD.target_outcome
        OR NEW.predecessor_saga_id IS DISTINCT FROM OLD.predecessor_saga_id
        OR NEW.lease_expires_at IS DISTINCT FROM OLD.lease_expires_at
        OR NEW.started_at <> OLD.started_at THEN
        RAISE EXCEPTION 'saga_instance % : intent columns are immutable', OLD.id;
    END IF;
    IF OLD.status IN ('COMPLETED', 'HANDED_OFF', 'QUARANTINED')
        AND (NEW.status <> OLD.status OR NEW.final_outcome IS DISTINCT FROM OLD.final_outcome) THEN
        RAISE EXCEPTION 'saga_instance % : status % is final', OLD.id, OLD.status;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER saga_instance_guard BEFORE UPDATE ON saga_instance
    FOR EACH ROW EXECUTE FUNCTION saga_instance_guard();
CREATE TRIGGER saga_instance_no_delete BEFORE DELETE ON saga_instance
    FOR EACH ROW EXECUTE FUNCTION reject_change();

CREATE TABLE saga_step (
    saga_id          uuid          NOT NULL REFERENCES saga_instance (id),
    step             varchar(32)   NOT NULL CHECK (step IN ('FENCE_INVENTORY', 'FENCE_PAYMENT', 'RESERVE_INVENTORY',
                         'AUTHORIZE_PAYMENT', 'COMMIT_INVENTORY', 'CAPTURE_PAYMENT', 'RELEASE_INVENTORY',
                         'RESTOCK_INVENTORY', 'VOID_PAYMENT', 'REFUND_PAYMENT')),
    stage            varchar(24)   NOT NULL,
    status           varchar(16)   NOT NULL CHECK (status IN ('PENDING', 'IN_FLIGHT', 'SUCCEEDED', 'FAILED',
                         'NOT_REQUIRED')),
    attempts         integer       NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts     integer       CHECK (max_attempts >= 1),
    next_attempt_at  timestamptz,
    step_deadline_at timestamptz,
    last_command_id  uuid,
    operation_key    varchar(100)  NOT NULL,
    outcome          varchar(64),
    last_error       varchar(500),
    -- The definitive reply's payload (fence replies carry the participant snapshot, §6.2.5).
    reply_payload    jsonb,
    completed_at     timestamptz,
    PRIMARY KEY (saga_id, step)
);
CREATE INDEX saga_step_in_flight_due ON saga_step (step_deadline_at) WHERE status = 'IN_FLIGHT';

CREATE FUNCTION saga_step_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status IN ('SUCCEEDED', 'FAILED', 'NOT_REQUIRED') AND NEW.status <> OLD.status THEN
        RAISE EXCEPTION 'saga_step %/% : status % is final', OLD.saga_id, OLD.step, OLD.status;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER saga_step_guard BEFORE UPDATE ON saga_step FOR EACH ROW EXECUTE FUNCTION saga_step_guard();

CREATE TABLE reconciliation_case (
    id                     uuid         PRIMARY KEY,
    order_id               uuid         NOT NULL REFERENCES orders (id),
    saga_id                uuid         REFERENCES saga_instance (id),
    reason                 varchar(32)  NOT NULL CHECK (reason IN ('OUTCOME_UNRESOLVED', 'RETRY_WINDOW_EXHAUSTED',
                               'REFUND_FAILED', 'INTENT_UNAVAILABLE', 'INTENT_CONFLICT', 'INVARIANT_VIOLATION',
                               'AUTO_RESOLUTION_EXHAUSTED')),
    status                 varchar(24)  NOT NULL CHECK (status IN ('OPEN', 'CLAIMED', 'AWAITING_OPERATOR',
                               'RESOLVED')),
    auto_attempts          integer      NOT NULL DEFAULT 0,
    next_attempt_at        timestamptz,
    claimed_by             varchar(128),
    claim_expires_at       timestamptz,
    control_operation_id   uuid,
    fence_generation       bigint,
    fence_inventory_status varchar(16),
    fence_payment_status   varchar(16),
    fence_deadline_at      timestamptz,
    fence_attempts         integer,
    last_observation       jsonb,
    resolution             varchar(16)  CHECK (resolution IN ('COMPLETE', 'RESUME', 'HANDOFF', 'ASSIGN_INTENT',
                               'CLOSE')),
    resolved_by            varchar(100),
    resolution_note        varchar(1000),
    opened_at              timestamptz  NOT NULL DEFAULT now(),
    resolved_at            timestamptz,
    version                bigint       NOT NULL DEFAULT 0,
    CONSTRAINT case_resolution_when_resolved CHECK ((status = 'RESOLVED') = (resolution IS NOT NULL))
);
-- I8: at most one unresolved case per order.
CREATE UNIQUE INDEX case_one_unresolved_per_order ON reconciliation_case (order_id) WHERE status <> 'RESOLVED';

CREATE TABLE reconciliation_case_event (
    id         uuid         PRIMARY KEY,
    case_id    uuid         NOT NULL REFERENCES reconciliation_case (id),
    event      varchar(48)  NOT NULL,
    actor      varchar(100) NOT NULL,
    detail     jsonb,
    created_at timestamptz  NOT NULL DEFAULT now()
);
CREATE TRIGGER reconciliation_case_event_append_only BEFORE UPDATE OR DELETE ON reconciliation_case_event
    FOR EACH ROW EXECUTE FUNCTION reject_change();

-- A customer cancel that arrives while the placement is still fencing (FENCE_PARTICIPANTS). A handoff
-- then would fence generation 2 at a participant that may not yet have accepted generation 1, and be
-- rejected; the request is honoured when both generation-1 fences are acknowledged (ADR-0007 §3).
CREATE TABLE saga_handoff_request (
    saga_id      uuid PRIMARY KEY REFERENCES saga_instance (id),
    trigger      varchar(40) NOT NULL CHECK (trigger IN ('CUSTOMER_CANCEL')),
    requested_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE saga_quarantine (
    saga_id          uuid         NOT NULL,
    order_id         uuid         NOT NULL,
    case_id          uuid         NOT NULL,
    raw_saga         jsonb        NOT NULL,
    raw_steps        jsonb        NOT NULL,
    snapshot_version bigint       NOT NULL,
    quarantined_by   varchar(100) NOT NULL,
    quarantined_at   timestamptz  NOT NULL DEFAULT now(),
    note             varchar(1000),
    PRIMARY KEY (saga_id, snapshot_version)
);
CREATE TRIGGER saga_quarantine_append_only BEFORE UPDATE OR DELETE ON saga_quarantine
    FOR EACH ROW EXECUTE FUNCTION reject_change();

-- Replies that did not drive the active saga: duplicates (F17), late or stale replies (F27),
-- informational messages. Recorded as facts, never applied to order state.
CREATE TABLE participant_observation (
    id              uuid         PRIMARY KEY,
    order_id        uuid         NOT NULL,
    message_id      uuid         NOT NULL,
    message_type    varchar(64)  NOT NULL,
    saga_id         uuid,
    saga_generation bigint,
    step            varchar(32),
    disposition     varchar(24)  NOT NULL CHECK (disposition IN ('DUPLICATE', 'STALE_SAGA', 'UNKNOWN_ORDER',
                        'SUSPENDED_SAGA', 'INFORMATIONAL', 'PARTICIPANT_STALE_REJECTION')),
    payload         jsonb        NOT NULL,
    received_at     timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX participant_observation_order ON participant_observation (order_id, received_at);
CREATE TRIGGER participant_observation_append_only BEFORE UPDATE OR DELETE ON participant_observation
    FOR EACH ROW EXECUTE FUNCTION reject_change();

-- API idempotency for order creation (§8.1).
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
