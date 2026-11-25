-- REQ-M2-003/004/007, REQ-X-007 Only M2 tables; old migrations stay unchanged.
CREATE TABLE IF NOT EXISTS booking_operation_receipt (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL CHECK (actor_id > 0),
    booking_id BIGINT NOT NULL REFERENCES room_booking(id),
    operation TEXT NOT NULL CHECK (operation IN ('approve','reject','cancel')),
    idempotency_key TEXT NOT NULL CHECK (length(idempotency_key) > 0),
    request_hash VARCHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    http_status INTEGER NOT NULL CHECK (http_status IN (200,202)),
    response_body JSONB NOT NULL CHECK (jsonb_typeof(response_body) = 'object'),
    finalized BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_booking_operation_receipt
    ON booking_operation_receipt(actor_id,booking_id,operation,
                                  booking_submission_key_digest(idempotency_key));

CREATE TABLE IF NOT EXISTS m2_writeback_outbox (
    id BIGSERIAL PRIMARY KEY,
    booking_id BIGINT NOT NULL REFERENCES room_booking(id),
    action TEXT NOT NULL CHECK (action IN ('BLOCK_ROOM','RELEASE_ROOM')),
    idempotency_key TEXT NOT NULL UNIQUE,
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SENT','DEAD')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_retry_at TIMESTAMPTZ NOT NULL,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    sent_at TIMESTAMPTZ,
    deleted_at TIMESTAMPTZ,
    UNIQUE(booking_id,action)
);
CREATE INDEX IF NOT EXISTS idx_m2_outbox_due
    ON m2_writeback_outbox(next_retry_at,id) WHERE status='PENDING' AND deleted_at IS NULL;
COMMENT ON COLUMN m2_writeback_outbox.payload IS
    'Original M1 request, persisted with approval; never contains contact phone or authentication token.';
COMMENT ON COLUMN booking_operation_receipt.response_body IS
    'First business response; finalized once after initial dispatch or accepted recovery. Worker does not rewrite it.';
