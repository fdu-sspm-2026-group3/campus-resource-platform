CREATE TABLE IF NOT EXISTS seat_reminder (
    id BIGSERIAL PRIMARY KEY,
    reservation_id BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL CHECK(kind IN ('BEFORE','GRACE')),
    payload JSONB NOT NULL,
    send_at TIMESTAMPTZ NOT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'PENDING' CHECK(state IN ('PENDING','ACCEPTED','CANCEL_PENDING','CANCELLED','SUPPRESSED','COMPLETED')),
    dispatch_started BOOLEAN NOT NULL DEFAULT false,
    message_id VARCHAR(200),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    UNIQUE(reservation_id,kind)
);
CREATE INDEX IF NOT EXISTS idx_seat_reminder_pending ON seat_reminder(next_attempt_at,id)
    WHERE state IN ('PENDING','CANCEL_PENDING','ACCEPTED');
CREATE TABLE IF NOT EXISTS reservation_cancel_receipt (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    request_key VARCHAR(128) NOT NULL,
    reservation_id BIGINT NOT NULL,
    response JSONB NOT NULL,
    UNIQUE(user_id,request_key)
);
