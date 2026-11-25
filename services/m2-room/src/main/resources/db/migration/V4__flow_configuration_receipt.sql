CREATE TABLE IF NOT EXISTS approval_flow_receipt (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL CHECK(actor_id > 0),
    room_id BIGINT NOT NULL CHECK(room_id > 0),
    idempotency_key TEXT NOT NULL CHECK(length(idempotency_key)>0),
    approver_id BIGINT NOT NULL CHECK(approver_id > 0),
    response_body JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_approval_flow_receipt
    ON approval_flow_receipt(actor_id,room_id,booking_submission_key_digest(idempotency_key));
