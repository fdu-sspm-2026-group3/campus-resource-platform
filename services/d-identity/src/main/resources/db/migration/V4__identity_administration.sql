-- REQ-D-001/006, ADR-0011. New metadata and minimal, durable administration history.
ALTER TABLE department ADD COLUMN IF NOT EXISTS description TEXT;
ALTER TABLE rbac_permission ADD COLUMN IF NOT EXISTS built_in BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS identity_change (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL REFERENCES app_user(id),
    resource_kind TEXT NOT NULL,
    resource_id BIGINT NOT NULL CHECK (resource_id > 0),
    action TEXT NOT NULL,
    before_value JSONB,
    after_value JSONB,
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_identity_change_resource
    ON identity_change(resource_kind,resource_id,created_at DESC,id DESC);
CREATE INDEX IF NOT EXISTS idx_identity_change_actor
    ON identity_change(actor_id,created_at DESC,id DESC);
COMMENT ON TABLE identity_change IS
    'REQ-D-001/006：受权管理变更，最小旧值/新值，不保存密码、令牌或密钥。';
