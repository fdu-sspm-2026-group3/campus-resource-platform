-- REQ-D-004: durable acceptance is independent of asynchronous query projection.
CREATE TABLE IF NOT EXISTS service_identity (
    user_id BIGINT PRIMARY KEY REFERENCES app_user(id) ON DELETE RESTRICT,
    service_code TEXT NOT NULL CHECK (service_code IN ('m1-seat','m2-room','m3-ticket','d-space','d-notify')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_service_identity_active
    ON service_identity(service_code) WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS audit_inbox (
    event_id TEXT PRIMARY KEY CHECK (length(event_id) > 0),
    service_code TEXT NOT NULL,
    submitter_id BIGINT NOT NULL REFERENCES app_user(id) ON DELETE RESTRICT,
    request_hash VARCHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    processed_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_audit_inbox_pending
    ON audit_inbox(next_attempt_at, event_id) WHERE processed_at IS NULL;

CREATE TABLE IF NOT EXISTS audit_request_receipt (
    caller_id BIGINT NOT NULL REFERENCES app_user(id) ON DELETE RESTRICT,
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(idempotency_key) > 0),
    request_hash VARCHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    event_id TEXT NOT NULL REFERENCES audit_inbox(event_id) ON DELETE RESTRICT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (caller_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS audit_event (
    event_id TEXT PRIMARY KEY REFERENCES audit_inbox(event_id) ON DELETE RESTRICT,
    service_code TEXT NOT NULL,
    actor_id BIGINT CHECK (actor_id > 0),
    actor_type TEXT NOT NULL CHECK (actor_type IN ('USER','SYSTEM')),
    action TEXT NOT NULL CHECK (length(action) > 0),
    resource_type TEXT NOT NULL CHECK (length(resource_type) > 0),
    resource_id TEXT NOT NULL CHECK (length(resource_id) > 0),
    occurred_at TIMESTAMPTZ NOT NULL,
    request_id UUID NOT NULL,
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (actor_type <> 'USER' OR actor_id IS NOT NULL)
);
CREATE INDEX IF NOT EXISTS idx_audit_event_time ON audit_event(occurred_at DESC,event_id);
CREATE INDEX IF NOT EXISTS idx_audit_event_actor ON audit_event(actor_id,occurred_at DESC);
CREATE INDEX IF NOT EXISTS idx_audit_event_resource ON audit_event(resource_type,resource_id,occurred_at DESC);

COMMENT ON TABLE service_identity IS 'ADR-0009: explicit trusted service binding; a header is not an identity.';
COMMENT ON TABLE audit_inbox IS 'REQ-D-004: accepted events survive process restart; 202 follows transaction commit.';
COMMENT ON TABLE audit_event IS 'Asynchronous query projection; original authenticated event payload retained.';
