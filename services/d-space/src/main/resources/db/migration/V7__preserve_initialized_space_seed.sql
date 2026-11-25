-- REQ-P-023: preserve merged seed SQL/checksum and administrator changes on replay.
CREATE TABLE IF NOT EXISTS space_seed_initialization (
    id SMALLINT PRIMARY KEY CHECK (id=1),
    initialized BOOLEAN NOT NULL
);
INSERT INTO space_seed_initialization(id,initialized)
SELECT 1,EXISTS(SELECT 1 FROM flyway_schema_history
    WHERE script='R__seed_space.sql' AND success)
ON CONFLICT(id) DO NOTHING;

CREATE OR REPLACE FUNCTION preserve_initialized_space_seed() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('csp.original_space_seed',true)='on'
        AND EXISTS(SELECT 1 FROM space_seed_initialization WHERE id=1 AND initialized) THEN
        RETURN NULL;
    END IF;
    RETURN NEW;
END $$;

DO $$
DECLARE target TEXT;
BEGIN
    FOREACH target IN ARRAY ARRAY['room','seat','room_weekly_open_window'] LOOP
        IF NOT EXISTS(SELECT 1 FROM pg_trigger
            WHERE tgrelid=target::regclass AND tgname='preserve_initialized_space_seed') THEN
            EXECUTE format('CREATE TRIGGER preserve_initialized_space_seed BEFORE INSERT ON %I '
                || 'FOR EACH ROW EXECUTE FUNCTION preserve_initialized_space_seed()',target);
        END IF;
    END LOOP;
END $$;
COMMENT ON TABLE space_seed_initialization IS
    'One-time original demo initialization; replay cannot recreate renamed/deleted resources or changed/cleared rules.';
