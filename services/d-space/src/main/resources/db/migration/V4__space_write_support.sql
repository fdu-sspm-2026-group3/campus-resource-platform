-- REQ-D-007: successful write replies and audit intent commit with their master-data changes.
-- Keep V3 and its availability receipts intact so previously issued keys still replay.
CREATE TABLE IF NOT EXISTS space_write_receipt (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL CHECK (actor_id > 0),
    operation VARCHAR(32) NOT NULL CHECK (operation IN (
        'ROOM_CREATE', 'ROOM_UPDATE', 'ROOM_DELETE', 'SEAT_BATCH_CREATE', 'SEAT_UPDATE'
    )),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(idempotency_key) > 0),
    room_id BIGINT NOT NULL REFERENCES room(id),
    request_hash VARCHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    response_status INTEGER NOT NULL,
    response_body JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    -- Include tombstones: a used key never becomes a new write after soft deletion.
    CONSTRAINT uq_space_write_actor_operation_key UNIQUE (actor_id, operation, idempotency_key),
    CONSTRAINT ck_space_write_reply CHECK (
        (operation = 'ROOM_DELETE' AND response_status = 204 AND response_body IS NULL)
        OR (response_body IS NOT NULL AND (
            (operation = 'ROOM_CREATE' AND response_status = 201 AND jsonb_typeof(response_body) = 'object')
            OR (operation IN ('ROOM_UPDATE', 'SEAT_UPDATE') AND response_status = 200
                AND jsonb_typeof(response_body) = 'object')
            OR (operation = 'SEAT_BATCH_CREATE' AND response_status = 201 AND jsonb_typeof(response_body) = 'array')
        ))
    )
);

CREATE INDEX IF NOT EXISTS idx_space_write_receipt_room ON space_write_receipt(room_id);

CREATE TABLE IF NOT EXISTS space_write_audit_outbox (
    id BIGSERIAL PRIMARY KEY,
    receipt_id BIGINT NOT NULL UNIQUE REFERENCES space_write_receipt(id),
    event_id UUID NOT NULL UNIQUE,
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DELIVERED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    delivered_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT ck_space_write_audit_delivery CHECK (
        (status = 'PENDING' AND delivered_at IS NULL)
        OR (status = 'DELIVERED' AND delivered_at IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_space_write_audit_pending
    ON space_write_audit_outbox(next_attempt_at, id)
    WHERE status = 'PENDING' AND deleted_at IS NULL;
