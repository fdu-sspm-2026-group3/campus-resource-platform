ALTER TABLE room_booking DROP CONSTRAINT IF EXISTS ck_room_booking_submission_snapshot;
ALTER TABLE room_booking ADD CONSTRAINT ck_room_booking_submission_snapshot CHECK (
 (duration_config_key IS NULL AND duration_config_version IS NULL AND max_booking_minutes_at_submit IS NULL)
 OR (duration_config_key = 'm2' || '.room.' || room_id::text || '.max-booking-minutes'
     AND duration_config_version IS NOT NULL AND max_booking_minutes_at_submit IS NOT NULL
     AND (approval_flow_version_id IS NOT NULL OR (rule_version_id IS NOT NULL AND rule_id IS NOT NULL)))
);
