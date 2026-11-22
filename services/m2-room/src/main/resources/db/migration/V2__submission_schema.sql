-- G2-15-M2 / REQ-M2-002、REQ-M2-003。真实教室和审批人的绑定在后续配置步骤写入。
CREATE TABLE IF NOT EXISTS approval_flow_version (
    id BIGSERIAL PRIMARY KEY,
    room_id BIGINT NOT NULL CHECK (room_id > 0),
    version_no BIGINT NOT NULL CHECK (version_no > 0),
    is_active BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    UNIQUE (room_id, version_no),
    -- 供申请按教室引用版本，避免把 A 教室的申请交给 B 教室的流程。
    UNIQUE (id, room_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_approval_flow_one_active_room
    ON approval_flow_version (room_id) WHERE is_active AND deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS approval_flow_node (
    id BIGSERIAL PRIMARY KEY,
    flow_version_id BIGINT NOT NULL REFERENCES approval_flow_version (id),
    level INTEGER NOT NULL CHECK (level > 0),
    approver_user_id BIGINT NOT NULL CHECK (approver_user_id > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    UNIQUE (flow_version_id, level)
);

-- 无法还原 V1 申请当时的配置，保留 NULL；受理新申请时由提交事务填写整组快照。
ALTER TABLE room_booking
    ADD COLUMN IF NOT EXISTS approval_flow_version_id BIGINT,
    ADD COLUMN IF NOT EXISTS duration_config_key TEXT,
    ADD COLUMN IF NOT EXISTS duration_config_version BIGINT CHECK (duration_config_version > 0),
    ADD COLUMN IF NOT EXISTS max_booking_minutes_at_submit INTEGER CHECK (max_booking_minutes_at_submit >= 60);

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'room_booking'::regclass
                   AND conname = 'fk_room_booking_flow_room') THEN
        ALTER TABLE room_booking ADD CONSTRAINT fk_room_booking_flow_room
            FOREIGN KEY (approval_flow_version_id, room_id) REFERENCES approval_flow_version (id, room_id);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'room_booking'::regclass
                   AND conname = 'ck_room_booking_submission_snapshot') THEN
        ALTER TABLE room_booking ADD CONSTRAINT ck_room_booking_submission_snapshot CHECK (
            num_nonnulls(approval_flow_version_id, duration_config_key,
                         duration_config_version, max_booking_minutes_at_submit) IN (0, 4)
            AND (duration_config_key IS NULL OR
                 duration_config_key = 'm2.room.' || room_id::text || '.max-booking-minutes')
        );
    END IF;
END $$;

ALTER TABLE approval_node
    ADD COLUMN IF NOT EXISTS approver_user_id BIGINT CHECK (approver_user_id > 0);

COMMENT ON COLUMN approval_node.approver_user_id IS
    '提交时该节点指定的 D-identity 用户 ID；以后切换流程只影响新申请。审批时仍须校验在线权限。';

-- 复合外键保证回执归属与申请一致，防止把另一位申请人的首次响应返回给当前用户。
CREATE UNIQUE INDEX IF NOT EXISTS uq_room_booking_id_applicant ON room_booking (id, applicant_id);

CREATE TABLE IF NOT EXISTS booking_submission_receipt (
    id BIGSERIAL PRIMARY KEY,
    applicant_id BIGINT NOT NULL,
    idempotency_key TEXT NOT NULL CHECK (length(idempotency_key) > 0),
    request_hash VARCHAR(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    booking_id BIGINT NOT NULL UNIQUE,
    http_status INTEGER NOT NULL CHECK (http_status = 201),
    response_body JSONB NOT NULL CHECK (jsonb_typeof(response_body) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,
    FOREIGN KEY (booking_id, applicant_id) REFERENCES room_booking (id, applicant_id)
);

-- 配置为 UTF-8 的业务库中，同一文本转为固定 UTF-8 字节后的摘要与会话设置无关。
-- 对无限长契约键索引固定长度摘要，避免长请求头超出 B-tree 条目上限。
CREATE OR REPLACE FUNCTION booking_submission_key_digest(key_text TEXT)
RETURNS BYTEA LANGUAGE SQL IMMUTABLE STRICT PARALLEL SAFE
RETURN pg_catalog.sha256(pg_catalog.convert_to(key_text, 'UTF8'));

-- 软删除仍保留首次占用的键。
CREATE UNIQUE INDEX IF NOT EXISTS uq_booking_submission_applicant_key
    ON booking_submission_receipt (applicant_id, booking_submission_key_digest(idempotency_key));

COMMENT ON COLUMN booking_submission_receipt.response_body IS
    '仅保存首次成功提交的契约响应；请求追踪头按每次调用生成，不保存原始请求或认证凭证。';
