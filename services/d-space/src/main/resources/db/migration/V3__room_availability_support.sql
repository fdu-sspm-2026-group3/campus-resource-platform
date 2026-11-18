-- REQ-D-011: persist successful replies and audit intent atomically with Room.active.
-- Actor IDs are identity-service identifiers, never cross-service database foreign keys.
CREATE TABLE IF NOT EXISTS room_availability_receipt (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL CHECK (actor_id > 0),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(idempotency_key) > 0),
    room_id BIGINT NOT NULL REFERENCES room(id),
    request_hash VARCHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    response_status INTEGER NOT NULL CHECK (response_status = 200),
    response_body JSONB NOT NULL CHECK (jsonb_typeof(response_body) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    -- Retain keys even after soft deletion: a previously used key must not write again.
    CONSTRAINT uq_room_availability_actor_key UNIQUE (actor_id, idempotency_key)
);

CREATE INDEX IF NOT EXISTS idx_room_availability_receipt_room
    ON room_availability_receipt(room_id);

CREATE TABLE IF NOT EXISTS room_availability_audit_outbox (
    id BIGSERIAL PRIMARY KEY,
    receipt_id BIGINT NOT NULL UNIQUE REFERENCES room_availability_receipt(id),
    event_id UUID NOT NULL UNIQUE,
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'DELIVERED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    delivered_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    CONSTRAINT ck_room_availability_audit_delivery CHECK (
        (status = 'PENDING' AND delivered_at IS NULL)
        OR (status = 'DELIVERED' AND delivered_at IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS idx_room_availability_audit_pending
    ON room_availability_audit_outbox(next_attempt_at, id)
    WHERE status = 'PENDING' AND deleted_at IS NULL;
