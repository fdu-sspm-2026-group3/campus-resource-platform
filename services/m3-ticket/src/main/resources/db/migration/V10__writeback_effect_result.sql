-- Only future successful confirmations record a real M1 result. Never reconstruct old SENT effects.
ALTER TABLE m3_outbox ADD COLUMN IF NOT EXISTS effect_result JSONB;
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_outbox_effect_result' AND conrelid = 'm3_outbox'::regclass
    ) THEN
        ALTER TABLE m3_outbox ADD CONSTRAINT ck_outbox_effect_result CHECK (
            effect_result IS NULL OR (
                status = 'SENT' AND action IN ('BLOCK_ROOM', 'RELEASE_ROOM')
                AND jsonb_typeof(effect_result) = 'object'
                AND effect_result->>'action' = action
                AND effect_result->'applied' = 'true'::jsonb
            ) IS TRUE
        );
    END IF;
END $$;
COMMENT ON COLUMN m3_outbox.effect_result IS
    'Real M1 success result atomically recorded with SENT; NULL means no persisted effect, never backfilled';
