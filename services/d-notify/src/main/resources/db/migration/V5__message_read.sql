CREATE TABLE IF NOT EXISTS notify_message_read (
    id BIGSERIAL PRIMARY KEY,
    message_id VARCHAR(64) NOT NULL REFERENCES notify_message(message_id),
    user_id BIGINT NOT NULL,
    read_at TIMESTAMPTZ NOT NULL,
    UNIQUE (message_id, user_id)
);
COMMENT ON COLUMN notify_message_read.user_id IS '个人数据：已读用户ID，仅本人收件箱使用';
CREATE INDEX IF NOT EXISTS ix_notify_read_user ON notify_message_read(user_id, message_id);
