-- REQ-D-007 / REQ-M2-002: the producer owns the default, consumers never guess it.
ALTER TABLE room ADD COLUMN IF NOT EXISTS room_type VARCHAR(40) NOT NULL DEFAULT 'GENERAL';
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname='ck_room_business_type') THEN
        ALTER TABLE room ADD CONSTRAINT ck_room_business_type
            CHECK (room_type ~ '^[A-Z][A-Z0-9_]{0,39}$');
    END IF;
END $$;
COMMENT ON COLUMN room.room_type IS
    'Persisted business type; legacy and unspecified new rooms default to GENERAL; v2 consumer returns type.';
