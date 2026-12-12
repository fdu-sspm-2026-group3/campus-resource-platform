-- REQ-M1-008：在基础角色种子之后初次授权，不恢复已撤权关系。
INSERT INTO rbac_permission (code, name, description, built_in)
VALUES ('SEAT_VIOLATION_RELEASE', '提前解除座位预约限制', '解除当前限制并保留违约记录', TRUE)
ON CONFLICT (code) DO NOTHING;

INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
FROM rbac_role r
JOIN rbac_permission p ON p.code = 'SEAT_VIOLATION_RELEASE' AND p.deleted_at IS NULL
WHERE r.code = 'SYSTEM_ADMIN' AND r.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM role_permission rp WHERE rp.role_id=r.id AND rp.permission_id=p.id)
ON CONFLICT DO NOTHING;
