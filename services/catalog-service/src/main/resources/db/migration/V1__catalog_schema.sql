-- Catalog schema (PROJECT_SPEC.md §4.3). Prices are exact decimals; the currency is an ISO 4217 code.
CREATE TABLE categories (
    id         uuid         PRIMARY KEY,
    name       varchar(100) NOT NULL,
    created_at timestamptz  NOT NULL,
    CONSTRAINT categories_name_trimmed CHECK (name = btrim(name) AND name <> '')
);
CREATE UNIQUE INDEX categories_name_unique ON categories (lower(name));

CREATE TABLE products (
    id          uuid          PRIMARY KEY,
    sku         varchar(64)   NOT NULL UNIQUE,
    name        varchar(200)  NOT NULL,
    description varchar(4000),
    price       numeric(12,2) NOT NULL,
    currency    varchar(3)    NOT NULL,
    status      varchar(16)   NOT NULL,
    category_id uuid          REFERENCES categories (id),
    created_at  timestamptz   NOT NULL,
    updated_at  timestamptz   NOT NULL,
    version     bigint        NOT NULL,
    CONSTRAINT products_sku_format CHECK (sku ~ '^[A-Z0-9][A-Z0-9-]{2,63}$'),
    CONSTRAINT products_name_trimmed CHECK (name = btrim(name) AND name <> ''),
    CONSTRAINT products_price_positive CHECK (price > 0),
    CONSTRAINT products_currency_format CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT products_status_known CHECK (status IN ('DRAFT', 'ACTIVE', 'ARCHIVED'))
);
CREATE INDEX products_status_created ON products (status, created_at DESC, id);
CREATE INDEX products_status_price ON products (status, price, id);
CREATE INDEX products_category ON products (category_id) WHERE category_id IS NOT NULL;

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
