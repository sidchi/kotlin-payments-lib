-- Routing state that must be shared by every instance of a payments service: processor pins and the reattempt ledger.
-- Flyway/Liquibase-compatible file name; apply it with your migration tool or PostgresRoutingSchema.create().

-- payment_route_pins: which processor holds an unresolved attempt for an idempotency key (RoutePins). One row per key,
-- written when a processor times out and removed when it gives a decision.
CREATE TABLE IF NOT EXISTS payment_route_pins (
    idempotency_key text        PRIMARY KEY CHECK (length(idempotency_key) BETWEEN 1 AND 255),
    processor_id    text        NOT NULL CHECK (length(processor_id) BETWEEN 1 AND 64),
    pinned_at       timestamptz NOT NULL
);

-- Retention sweeps delete pins nobody resolved.
CREATE INDEX IF NOT EXISTS payment_route_pins_pinned_at
    ON payment_route_pins (pinned_at);

-- payment_attempts: the AttemptLedger's rolling-window record. One row per (credential, processor, key): the same key
-- re-sent to the same processor is one attempt. credential_id is a SHA-256 of the token, never the token. Rows are
-- written and changed only under a per-credential advisory lock, so the limit check and the insert are one step.
CREATE TABLE IF NOT EXISTS payment_attempts (
    credential_id   text        NOT NULL CHECK (length(credential_id) BETWEEN 1 AND 128),
    processor_id    text        NOT NULL CHECK (length(processor_id) BETWEEN 1 AND 64),
    idempotency_key text        NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 255),
    attempted_at    timestamptz NOT NULL,
    in_flight       integer     NOT NULL CHECK (in_flight >= 0),
    counted         boolean     NOT NULL,
    PRIMARY KEY (credential_id, processor_id, idempotency_key)
);

-- The admission query: every live attempt of one credential.
CREATE INDEX IF NOT EXISTS payment_attempts_credential_attempted_at
    ON payment_attempts (credential_id, attempted_at);

-- Retention sweeps delete attempts older than the longest window.
CREATE INDEX IF NOT EXISTS payment_attempts_attempted_at
    ON payment_attempts (attempted_at);

-- payment_credential_locks: credentials the issuer answered with a never-retry decline. Permanent: a lock is only
-- lifted by an operator or by a new token, which is a new credential_id.
CREATE TABLE IF NOT EXISTS payment_credential_locks (
    credential_id text        PRIMARY KEY CHECK (length(credential_id) BETWEEN 1 AND 128),
    reason        text        NOT NULL,
    locked_at     timestamptz NOT NULL
);
