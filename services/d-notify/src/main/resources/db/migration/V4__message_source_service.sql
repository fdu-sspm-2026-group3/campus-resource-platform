-- History has no trusted creator proof; leave its source unknown rather than infer from biz_key.
ALTER TABLE notify_message ADD COLUMN IF NOT EXISTS source_service VARCHAR(32);
CREATE INDEX IF NOT EXISTS ix_notify_message_source_service
    ON notify_message (source_service, created_at DESC);
