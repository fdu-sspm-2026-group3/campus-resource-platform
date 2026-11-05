-- A source reference identifies one lifecycle, independent of the chosen room.
-- Duplicate legacy source references fail migration visibly; never discard history.
CREATE UNIQUE INDEX IF NOT EXISTS uq_room_block_source_ref ON room_block(source, source_ref);

CREATE TABLE IF NOT EXISTS room_block_operation (
    operation VARCHAR(8) NOT NULL CHECK (operation IN ('block','release')),
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (operation, idempotency_key)
);

CREATE TABLE IF NOT EXISTS room_block_audit_outbox (
    event_id VARCHAR(128) PRIMARY KEY,
    payload JSONB NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SENT')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_room_block_audit_pending
    ON room_block_audit_outbox(next_attempt_at) WHERE status='PENDING';
