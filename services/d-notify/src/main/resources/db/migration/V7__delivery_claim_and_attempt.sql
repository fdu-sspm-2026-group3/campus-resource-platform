ALTER TABLE notify_message ADD COLUMN IF NOT EXISTS requested_channel VARCHAR(16);
ALTER TABLE notify_message ADD COLUMN IF NOT EXISTS delivery_claim VARCHAR(64);
ALTER TABLE notify_message ADD COLUMN IF NOT EXISTS delivery_claim_until TIMESTAMPTZ;
COMMENT ON COLUMN notify_message.requested_channel IS '新消息原始路由指令，旧记录为空，不推测历史请求';
CREATE TABLE IF NOT EXISTS notify_delivery_attempt (
    id BIGSERIAL PRIMARY KEY,
    message_id VARCHAR(64) NOT NULL REFERENCES notify_message(message_id),
    sequence INTEGER NOT NULL,
    channel VARCHAR(16) NOT NULL,
    success BOOLEAN NOT NULL,
    error TEXT,
    attempted_at TIMESTAMPTZ NOT NULL,
    UNIQUE(message_id, sequence)
);
CREATE INDEX IF NOT EXISTS ix_notify_delivery_claim ON notify_message(delivery_claim_until)
    WHERE delivery_claim IS NOT NULL;
