CREATE TABLE IF NOT EXISTS room_checkin_code (
    id BIGSERIAL PRIMARY KEY,
    room_id BIGINT NOT NULL,
    code_date DATE NOT NULL,
    code VARCHAR(12) NOT NULL UNIQUE,
    UNIQUE(room_id, code_date)
);
CREATE TABLE IF NOT EXISTS seat_checkin_receipt (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    request_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response JSONB NOT NULL,
    UNIQUE(user_id,request_key)
);
