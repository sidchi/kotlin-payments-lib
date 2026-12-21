-- Durable retry runs. One row per retry run, keyed by the run's base idempotency key.
--
-- A SCHEDULED row is a run parked until run_at (request and history are flat jsonb written by RetryJobCodec).
-- Workers claim due rows with FOR UPDATE SKIP LOCKED. Every claim bumps `fence`; results are accepted only from the
-- holder of the latest fence, so a worker that stalled past its lease cannot overwrite a newer worker's progress.
-- lease_expires_at is NULL while nobody holds the row. DONE rows are kept for audit until purged.
-- Flyway/Liquibase-compatible file name; apply it with your migration tool or PostgresRetrySchema.create().
CREATE TABLE IF NOT EXISTS payment_retry_jobs (
    id               text        PRIMARY KEY CHECK (length(id) BETWEEN 1 AND 255),
    request          jsonb       NOT NULL,
    history          jsonb       NOT NULL,
    state            text        NOT NULL CHECK (state IN ('SCHEDULED', 'DONE')),
    run_at           timestamptz NOT NULL,
    fence            bigint      NOT NULL CHECK (fence >= 0),
    claims           integer     NOT NULL CHECK (claims >= 0),
    lease_expires_at timestamptz,
    created_at       timestamptz NOT NULL,
    updated_at       timestamptz NOT NULL,
    CONSTRAINT payment_retry_jobs_done_unleased CHECK (state <> 'DONE' OR lease_expires_at IS NULL)
);

-- The claim query: due, unfinished rows in run order.
CREATE INDEX IF NOT EXISTS payment_retry_jobs_due
    ON payment_retry_jobs (run_at, id)
    WHERE state = 'SCHEDULED';

-- Retention sweeps delete old DONE rows.
CREATE INDEX IF NOT EXISTS payment_retry_jobs_done_updated_at
    ON payment_retry_jobs (updated_at)
    WHERE state = 'DONE';
