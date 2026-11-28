CREATE TABLE IF NOT EXISTS notify_delivery_address (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL UNIQUE,
    email VARCHAR(254),
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE IF NOT EXISTS notify_delivery_address_receipt (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    intent_key VARCHAR(128) NOT NULL,
    email VARCHAR(254),
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE(user_id, intent_key)
);
COMMENT ON COLUMN notify_delivery_address.email IS '个人数据：本人专门登记的通知邮箱，未经所有权验证；仅本人读写';
COMMENT ON COLUMN notify_delivery_address_receipt.email IS '个人数据：本人地址首次回执；不得在其他主体响应或日志暴露';
