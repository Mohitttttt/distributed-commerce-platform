-- Notification service schema (PROJECT_SPEC.md §4.7, ADR-0009).

-- Recipient addresses, kept from UserRegistered: order events carry only customerId, and a service
-- never reads another service's database (AGENTS.md rule 6).
CREATE TABLE recipient (
    user_id         uuid PRIMARY KEY,
    email           varchar(320) NOT NULL,
    source_event_id uuid         NOT NULL,
    registered_at   timestamptz  NOT NULL,
    created_at      timestamptz  NOT NULL DEFAULT now()
);

-- One notification per source event (sourceEventId unique, §4.7). Customer notifications belong to
-- a user; operator notifications (reconciliation cases) have none. Delivery runs with no
-- transaction open (ADR-0009): a short transaction claims the notification until claimed_until and
-- counts the attempt, the message is sent, and another short transaction records the result.
-- FAILED means the event was parked in notification.events.q.dlq.
CREATE TABLE notification (
    id              uuid PRIMARY KEY,
    user_id         uuid,
    audience        varchar(16)  NOT NULL CHECK (audience IN ('CUSTOMER', 'OPERATOR')),
    type            varchar(40)  NOT NULL CHECK (type IN ('USER_REGISTERED', 'ORDER_CONFIRMED', 'ORDER_REJECTED',
                        'ORDER_CANCELLED', 'ORDER_REFUNDED', 'RECONCILIATION_REQUIRED')),
    channel         varchar(16)  NOT NULL CHECK (channel IN ('EMAIL', 'IN_APP')),
    recipient       varchar(320),
    status          varchar(16)  NOT NULL CHECK (status IN ('PENDING', 'SENT', 'FAILED')),
    subject         varchar(200) NOT NULL,
    body            varchar(4000) NOT NULL,
    payload         jsonb        NOT NULL,
    source_event_id uuid         NOT NULL UNIQUE,
    source_type     varchar(64)  NOT NULL,
    attempts        integer      NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    claimed_until   timestamptz,
    last_error      varchar(500),
    created_at      timestamptz  NOT NULL DEFAULT now(),
    sent_at         timestamptz,
    CONSTRAINT notification_owner CHECK ((audience = 'CUSTOMER') = (user_id IS NOT NULL)),
    CONSTRAINT notification_email_recipient CHECK ((channel = 'EMAIL') = (recipient IS NOT NULL)),
    CONSTRAINT notification_sent CHECK ((status = 'SENT') = (sent_at IS NOT NULL)),
    CONSTRAINT notification_claim CHECK (status = 'PENDING' OR claimed_until IS NULL)
);
CREATE INDEX notification_by_user ON notification (user_id, created_at DESC) WHERE user_id IS NOT NULL;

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
