-- REQ-D-005 / REQ-M2-002 The operator must obtain the actual room from D-space HTTP.
-- Opt-in for an isolated test stack; zero is disabled, no production initialization.
INSERT INTO system_config (config_key, config_value)
SELECT 'm2' || '.' || 'room.' || '${m2DemoRoomId}' || '.max-booking-minutes', '60'::jsonb
WHERE right(current_database(), 5) = '_test'
  AND '${m2DemoRoomId}' ~ '^[1-9][0-9]{0,18}$'
  AND CASE WHEN '${m2DemoRoomId}' ~ '^[1-9][0-9]{0,18}$'
           THEN CAST('${m2DemoRoomId}' AS NUMERIC) <= 9223372036854775807 ELSE FALSE END
ON CONFLICT (config_key) DO NOTHING;
