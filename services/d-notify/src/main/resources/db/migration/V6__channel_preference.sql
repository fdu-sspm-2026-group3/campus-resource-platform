CREATE TABLE IF NOT EXISTS notify_channel_preference (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL UNIQUE,
    channels JSONB NOT NULL DEFAULT '[]',
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE IF NOT EXISTS notify_preference_receipt (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    intent_key VARCHAR(128) NOT NULL,
    channels JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE(user_id, intent_key)
);
COMMENT ON COLUMN notify_channel_preference.user_id IS '个人数据：仅本人读写的渠道顺序';
