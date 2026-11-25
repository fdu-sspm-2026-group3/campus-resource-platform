-- ADR-0009 / REQ-D-001,004. Add exact capabilities without resetting any existing grant.
INSERT INTO rbac_permission(code,name,description) VALUES
 ('IDENTITY_MANAGE','维护身份与授权','P4 身份主数据、角色、权限及服务账号管理'),
 ('IDENTITY_AUTHORIZE_ANY','受控跨主体权限查询','显式授权的管理员或注册服务查询指定用户'),
 ('AUDIT_SUBMIT','服务审计上报','还须匹配有效服务账号、签名声明和调用方名称'),
 ('AUDIT_READ','读取操作审计','按筛选条件受控读取审计记录'),
 ('NOTIFY_ADMIN','维护通知模板','D-notify 模板管理写接口')
ON CONFLICT(code) DO NOTHING;

INSERT INTO role_permission(role_id,permission_id)
SELECT r.id,p.id FROM rbac_role r CROSS JOIN rbac_permission p
WHERE r.code='SYSTEM_ADMIN' AND r.built_in AND r.deleted_at IS NULL AND p.deleted_at IS NULL
  AND p.code IN ('IDENTITY_MANAGE','IDENTITY_AUTHORIZE_ANY','AUDIT_READ','NOTIFY_ADMIN')
  AND NOT EXISTS (SELECT 1 FROM role_permission rp WHERE rp.role_id=r.id AND rp.permission_id=p.id)
ON CONFLICT DO NOTHING;
