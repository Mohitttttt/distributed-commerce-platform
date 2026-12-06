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
