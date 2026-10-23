-- Successful creation responses survive later master-data/configuration changes.
-- Existing reservation idempotency keys remain untouched for compatibility.
CREATE TABLE IF NOT EXISTS reservation_creation (
    user_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, idempotency_key)
);
