-- REQ-M1-008：保留原始违约，单独记录解除及新的计数边界。
CREATE TABLE IF NOT EXISTS seat_violation_release (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    trigger_violation_id BIGINT NOT NULL,
    through_violation_id BIGINT NOT NULL,
    reason VARCHAR(200) NOT NULL,
    previous_suspended_until TIMESTAMPTZ NOT NULL,
    released_at TIMESTAMPTZ NOT NULL,
    UNIQUE (actor_id, idempotency_key),
    CHECK (through_violation_id >= trigger_violation_id)
);

CREATE INDEX IF NOT EXISTS idx_seat_violation_release_boundary
    ON seat_violation_release(user_id, through_violation_id DESC);
