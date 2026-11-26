-- A rejected atomic claim remains rejected after response loss and later resource changes.
CREATE TABLE IF NOT EXISTS room_claim_conflict_receipt (
    id BIGSERIAL PRIMARY KEY,
    idempotency_key VARCHAR(128) NOT NULL UNIQUE,
    request_hash VARCHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    response JSONB NOT NULL CHECK (jsonb_typeof(response) = 'object'),
    created_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ
);
COMMENT ON TABLE room_claim_conflict_receipt IS
    'Durable ROOM_TIME_CONFLICT results; never expired or rewritten to reverse an original claim.';
