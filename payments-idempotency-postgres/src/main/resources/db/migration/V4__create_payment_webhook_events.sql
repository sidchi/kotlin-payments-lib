-- Processor webhook events that have been fully handled (WebhookEventStore), so redeliveries are no-ops on every
-- instance. Flyway/Liquibase-compatible file name; apply it with your migration tool or PostgresWebhookSchema.create().

-- One row per (processor, event id): event ids are only unique per processor.
CREATE TABLE IF NOT EXISTS payment_webhook_events (
    processor_id text        NOT NULL CHECK (length(processor_id) BETWEEN 1 AND 64),
    event_id     text        NOT NULL CHECK (length(event_id) BETWEEN 1 AND 255),
    processed_at timestamptz NOT NULL,
    PRIMARY KEY (processor_id, event_id)
);

-- Retention sweeps delete events older than the processors' redelivery schedules.
CREATE INDEX IF NOT EXISTS payment_webhook_events_processed_at
    ON payment_webhook_events (processed_at);
