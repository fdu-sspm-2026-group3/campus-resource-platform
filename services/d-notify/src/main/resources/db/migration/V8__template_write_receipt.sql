-- New optional template intents; preserve existing templates and V1-V7 checksums.
CREATE TABLE IF NOT EXISTS notify_template_receipt (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    operation VARCHAR(16) NOT NULL,
    template_code VARCHAR(64) NOT NULL,
    intent_key VARCHAR(128) NOT NULL,
    request_fingerprint VARCHAR(64) NOT NULL,
    response_json TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (actor_id, operation, template_code, intent_key)
);
COMMENT ON COLUMN notify_template_receipt.actor_id IS '个人数据：仅当前同一授权主体可重放其模板操作回执';
COMMENT ON COLUMN notify_template_receipt.response_json IS '首次业务响应JSON；不保存JWT或请求追踪头，不随后续模板编辑变化';
