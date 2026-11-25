-- G2-15-M1 / REQ-D-005, REQ-M2-002.
-- Opt-in only: D-space HTTP confirmed room 2 ("3 号楼 201") on the local dev stack.
-- Other installations must verify their room ID and explicitly set M2_DEMO_ROOM_ID.
-- Never assume an example ID exists in test/prod; never overwrite administrator configuration.
INSERT INTO system_config (config_key, config_value)
SELECT 'm2.room.' || '${m2DemoRoomId}' || '.max-booking-minutes', '60'::jsonb
WHERE right(current_database(), 4) = '_dev'
  AND '${m2DemoRoomId}' ~ '^[1-9][0-9]{0,18}$'
  AND CASE WHEN '${m2DemoRoomId}' ~ '^[1-9][0-9]{0,18}$'
           THEN CAST('${m2DemoRoomId}' AS NUMERIC) <= 9223372036854775807 ELSE FALSE END
ON CONFLICT (config_key) DO NOTHING;
