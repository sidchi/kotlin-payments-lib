-- One row per charge that has been reversed at least once. Claims lock it, so balance checks on one charge queue up.
CREATE TABLE IF NOT EXISTS payment_refund_charges (
    processor_id  VARCHAR(64)  NOT NULL,
    charge_id     VARCHAR(255) NOT NULL,
    amount_minor  BIGINT       NOT NULL CHECK (amount_minor > 0),
    currency      CHAR(3)      NOT NULL,
    PRIMARY KEY (processor_id, charge_id)
);

-- Voids and refunds. PENDING and SUCCEEDED rows count against the charge's refundable balance.
CREATE TABLE IF NOT EXISTS payment_reversals (
    idempotency_key  VARCHAR(255) PRIMARY KEY,
    processor_id     VARCHAR(64)  NOT NULL,
    charge_id        VARCHAR(255) NOT NULL,
    requested_minor  BIGINT,
    amount_minor     BIGINT       NOT NULL CHECK (amount_minor > 0),
    type             VARCHAR(16)  NOT NULL CHECK (type IN ('VOID', 'REFUND')),
    status           VARCHAR(16)  NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'REJECTED')),
    attempt          INTEGER      NOT NULL CHECK (attempt >= 1),
    lease_expires_at TIMESTAMPTZ  NOT NULL,
    reversal_id      VARCHAR(255),
    rejection        VARCHAR(32),
    FOREIGN KEY (processor_id, charge_id) REFERENCES payment_refund_charges (processor_id, charge_id)
);

CREATE INDEX IF NOT EXISTS payment_reversals_charge_idx ON payment_reversals (processor_id, charge_id);
