-- REQ-M1-008: runs after R__seed_identity on a clean database.
INSERT INTO system_config (config_key, config_value)
VALUES ('m1.violation.ban-days', '7'::jsonb)
ON CONFLICT (config_key) DO NOTHING;

INSERT INTO rbac_permission (code, name, description)
VALUES ('SEAT_VIOLATION_READ_ALL', '跨用户查询座位违约', 'M1 GET /violations 全校或按用户查询')
ON CONFLICT (code) DO NOTHING;

-- Do not restore a grant that an administrator has explicitly revoked.
INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
FROM rbac_role r
CROSS JOIN rbac_permission p
WHERE r.code IN ('SYSTEM_ADMIN', 'OPERATIONS_ADMIN') AND p.code = 'SEAT_VIOLATION_READ_ALL'
  AND r.deleted_at IS NULL AND p.deleted_at IS NULL
  AND NOT EXISTS (
      SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id
  )
ON CONFLICT DO NOTHING;
