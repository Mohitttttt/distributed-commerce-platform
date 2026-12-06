-- Transactional outbox for identity events (Phase 6, ADR-0009): UserRegistered is written in the
-- registration transaction and relayed to commerce.events/identity.user-registered.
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
