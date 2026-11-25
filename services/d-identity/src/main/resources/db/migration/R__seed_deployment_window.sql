-- REQ-D-005 / REQ-P-017: declared deployment window; never overwrite administrator values.
INSERT INTO system_config (config_key, config_value)
VALUES ('deploy.window', '"20:00-22:00"'::jsonb)
ON CONFLICT (config_key) DO NOTHING;
