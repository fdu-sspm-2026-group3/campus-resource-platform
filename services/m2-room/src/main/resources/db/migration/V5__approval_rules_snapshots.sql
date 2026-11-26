CREATE TABLE IF NOT EXISTS approval_rule_version (
 id BIGSERIAL PRIMARY KEY, is_active BOOLEAN NOT NULL DEFAULT FALSE,
 created_at TIMESTAMPTZ NOT NULL, deleted_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_active_rule_version ON approval_rule_version(is_active)
 WHERE is_active AND deleted_at IS NULL;
CREATE TABLE IF NOT EXISTS approval_rule (
 id BIGSERIAL PRIMARY KEY, version_id BIGINT NOT NULL REFERENCES approval_rule_version(id),
 room_type TEXT NOT NULL, purpose TEXT NOT NULL,
 min_minutes INTEGER NOT NULL CHECK(min_minutes>0),
 max_minutes INTEGER NOT NULL CHECK(max_minutes>=min_minutes),
 priority INTEGER NOT NULL, created_at TIMESTAMPTZ NOT NULL, deleted_at TIMESTAMPTZ
);
CREATE TABLE IF NOT EXISTS approval_rule_node (
 id BIGSERIAL PRIMARY KEY, rule_id BIGINT NOT NULL REFERENCES approval_rule(id),
 level INTEGER NOT NULL CHECK(level BETWEEN 1 AND 8),
 approver_user_id BIGINT NOT NULL CHECK(approver_user_id>0),
 timeout_minutes INTEGER NOT NULL CHECK(timeout_minutes BETWEEN 1 AND 525600),
 created_at TIMESTAMPTZ NOT NULL, deleted_at TIMESTAMPTZ, UNIQUE(rule_id,level)
);
CREATE TABLE IF NOT EXISTS approval_rule_receipt (
 id BIGSERIAL PRIMARY KEY, actor_id BIGINT NOT NULL, idempotency_key TEXT NOT NULL,
 request_body JSONB NOT NULL, response_body JSONB NOT NULL,
 created_at TIMESTAMPTZ NOT NULL, deleted_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_rule_receipt ON approval_rule_receipt(actor_id,booking_submission_key_digest(idempotency_key));
ALTER TABLE room_booking ADD COLUMN IF NOT EXISTS rule_version_id BIGINT REFERENCES approval_rule_version(id);
ALTER TABLE room_booking ADD COLUMN IF NOT EXISTS rule_id BIGINT REFERENCES approval_rule(id);
ALTER TABLE approval_node ADD COLUMN IF NOT EXISTS assigned_approver_id BIGINT CHECK(assigned_approver_id>0);
ALTER TABLE approval_node ADD COLUMN IF NOT EXISTS timeout_minutes INTEGER CHECK(timeout_minutes BETWEEN 1 AND 525600);
-- Legacy nodes keep their historical lack of deadline; new legacy submissions use explicit configurable timeout.
COMMENT ON COLUMN approval_node.assigned_approver_id IS 'Current assignee; approver_user_id remains original immutable snapshot.';
