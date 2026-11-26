CREATE TABLE IF NOT EXISTS m2_event_outbox (
 id BIGSERIAL PRIMARY KEY, booking_id BIGINT NOT NULL REFERENCES room_booking(id),
 channel TEXT NOT NULL CHECK(channel IN ('AUDIT','NOTIFY')), event_key TEXT NOT NULL UNIQUE,
 payload JSONB NOT NULL, status TEXT NOT NULL DEFAULT 'PENDING' CHECK(status IN ('PENDING','SENT','DEAD')),
 attempts INTEGER NOT NULL DEFAULT 0, next_retry_at TIMESTAMPTZ NOT NULL,
 lease_version BIGINT NOT NULL DEFAULT 0, last_error TEXT, created_at TIMESTAMPTZ NOT NULL,
 updated_at TIMESTAMPTZ NOT NULL, sent_at TIMESTAMPTZ, deleted_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_m2_event_due ON m2_event_outbox(next_retry_at,id)
 WHERE status='PENDING' AND deleted_at IS NULL;
CREATE TABLE IF NOT EXISTS m2_management_receipt (
 id BIGSERIAL PRIMARY KEY, actor_id BIGINT NOT NULL, resource_id BIGINT NOT NULL,
 kind TEXT NOT NULL, idempotency_key TEXT NOT NULL, response_body JSONB NOT NULL,
 created_at TIMESTAMPTZ NOT NULL, deleted_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_m2_management_receipt ON m2_management_receipt(
 actor_id,resource_id,kind,booking_submission_key_digest(idempotency_key));
ALTER TABLE m2_writeback_outbox ADD COLUMN IF NOT EXISTS lease_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE m2_writeback_outbox ADD COLUMN IF NOT EXISTS response_body JSONB;
