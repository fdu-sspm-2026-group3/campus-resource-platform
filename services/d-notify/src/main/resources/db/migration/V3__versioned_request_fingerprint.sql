-- REQ-D-012：为结构化指纹的 v2: 前缀留空间，不改写历史回执。
-- 重放此迁移不缩短列，不覆盖任何业务数据。
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'notify_message'
          AND column_name = 'request_fingerprint' AND character_maximum_length < 128
    ) THEN
        ALTER TABLE notify_message ALTER COLUMN request_fingerprint TYPE VARCHAR(128);
    END IF;
END $$;
