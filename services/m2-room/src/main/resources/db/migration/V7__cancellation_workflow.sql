ALTER TABLE room_booking ADD COLUMN IF NOT EXISTS cancellation_round INTEGER NOT NULL DEFAULT 0 CHECK(cancellation_round>=0);
CREATE TABLE IF NOT EXISTS cancellation_node (
 id BIGSERIAL PRIMARY KEY, booking_id BIGINT NOT NULL REFERENCES room_booking(id),
 round INTEGER NOT NULL CHECK(round>0), level INTEGER NOT NULL CHECK(level BETWEEN 1 AND 8),
 approver_user_id BIGINT NOT NULL CHECK(approver_user_id>0),
 assigned_approver_id BIGINT NOT NULL CHECK(assigned_approver_id>0),
 timeout_minutes INTEGER NOT NULL CHECK(timeout_minutes BETWEEN 1 AND 525600),
 status TEXT NOT NULL CHECK(status IN ('NOT_STARTED','PENDING','APPROVED','REJECTED','EXPIRED','CANCELLED')),
 deadline_at TIMESTAMPTZ, created_at TIMESTAMPTZ NOT NULL, updated_at TIMESTAMPTZ NOT NULL,
 deleted_at TIMESTAMPTZ, UNIQUE(booking_id,round,level)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_cancel_one_pending ON cancellation_node(booking_id)
 WHERE status='PENDING' AND deleted_at IS NULL;
ALTER TABLE room_booking DROP CONSTRAINT IF EXISTS ck_room_booking_status;
ALTER TABLE room_booking ADD CONSTRAINT ck_room_booking_status CHECK (
 status ~ '^PENDING_L[1-9][0-9]*$' OR status ~ '^CANCEL_PENDING_L[1-8]$'
 OR status IN ('APPROVAL_PENDING_SYNC','APPROVED','REJECTED','EXPIRED','CANCELLED'));
ALTER TABLE room_booking DROP CONSTRAINT IF EXISTS ck_room_booking_current_level;
ALTER TABLE room_booking ADD CONSTRAINT ck_room_booking_current_level CHECK (
 ((status='PENDING_L'||current_level::text OR status='CANCEL_PENDING_L'||current_level::text) AND current_level>0)
 OR (status IN ('APPROVAL_PENDING_SYNC','APPROVED','REJECTED','EXPIRED','CANCELLED') AND current_level IS NULL));
ALTER TABLE approval_record DROP CONSTRAINT IF EXISTS approval_record_action_check;
ALTER TABLE approval_record ADD CONSTRAINT approval_record_action_check CHECK (
 action IN ('SUBMITTED','APPROVED','REJECTED','EXPIRED','CANCELLED','TRANSFERRED','TAKEN_OVER',
 'CANCEL_REQUESTED','CANCEL_APPROVED','CANCEL_REJECTED','CANCEL_EXPIRED','SYNC_FAILED','SYNC_CONFIRMED','COMPENSATION_RETRIED'));
ALTER TABLE approval_record DROP CONSTRAINT IF EXISTS ck_approval_record_from_status;
ALTER TABLE approval_record DROP CONSTRAINT IF EXISTS ck_approval_record_to_status;
ALTER TABLE approval_record ADD COLUMN IF NOT EXISTS details JSONB NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE booking_operation_receipt DROP CONSTRAINT IF EXISTS booking_operation_receipt_operation_check;
ALTER TABLE booking_operation_receipt ADD CONSTRAINT booking_operation_receipt_operation_check
 CHECK(operation IN ('approve','reject','cancel','transfer','takeover'));
ALTER TABLE booking_operation_receipt DROP CONSTRAINT IF EXISTS booking_operation_receipt_http_status_check;
ALTER TABLE booking_operation_receipt ADD CONSTRAINT booking_operation_receipt_http_status_check CHECK(http_status IN (200,202,409));
ALTER TABLE m2_writeback_outbox DROP CONSTRAINT IF EXISTS m2_writeback_outbox_action_check;
ALTER TABLE m2_writeback_outbox ADD CONSTRAINT m2_writeback_outbox_action_check CHECK(action IN ('BLOCK_ROOM','CLAIM_ROOM','RELEASE_ROOM'));
