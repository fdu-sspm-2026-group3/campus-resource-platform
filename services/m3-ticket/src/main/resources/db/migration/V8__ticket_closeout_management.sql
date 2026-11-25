CREATE TABLE IF NOT EXISTS m3_repairers (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL UNIQUE CHECK (user_id > 0),
    enabled BOOLEAN NOT NULL,
    categories JSONB NOT NULL,
    room_ids JSONB NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
COMMENT ON COLUMN m3_repairers.user_id IS 'identity主体引用，仅保留ID，不复制个人资料';

CREATE TABLE IF NOT EXISTS m3_admin_receipts (
    id BIGSERIAL PRIMARY KEY,
    operator_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_fingerprint VARCHAR(64) NOT NULL,
    response JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE(operator_id, idempotency_key)
);
CREATE TABLE IF NOT EXISTS m3_recovery_log (
    id BIGSERIAL PRIMARY KEY,
    queue VARCHAR(16) NOT NULL CHECK (queue IN ('BUSINESS', 'AUDIT')),
    outbox_id BIGINT NOT NULL,
    operator_id BIGINT NOT NULL,
    reason VARCHAR(500) NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL
);
COMMENT ON COLUMN m3_recovery_log.reason IS '人工处置说明，仅管理权限可访问，不外发集中审计';

CREATE TABLE IF NOT EXISTS m3_audit_outbox (
    id BIGSERIAL PRIMARY KEY,
    event_id VARCHAR(128) NOT NULL UNIQUE,
    payload JSONB NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SENT','DEAD')),
    attempts INTEGER NOT NULL DEFAULT 0,
    generation BIGINT NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMPTZ NOT NULL,
    last_error VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_m3_audit_due ON m3_audit_outbox(next_retry_at) WHERE status='PENDING';

-- Existing attempts remain a monotonic fencing generation; recovery resets only its own budget.
ALTER TABLE m3_outbox ADD COLUMN IF NOT EXISTS retry_base INTEGER NOT NULL DEFAULT 0;
