-- ADR-0015: exact operation capabilities; do not change FACILITY_ADMIN.
INSERT INTO rbac_permission(code,name,description,built_in) VALUES
 ('TICKET_REPORT','上报和处理本人报修','M3 上报、本人验收/退回/撤销/评价',TRUE),
 ('TICKET_READ','读取相关工单','M3 列表、详情、时间线，仍按业务归属裁剪',TRUE),
 ('TICKET_DISPATCH','派单和改派','M3 工单派单，不替代维修归属',TRUE),
 ('TICKET_REPAIR','维修工单','M3 被派维修人员开工和完工',TRUE),
 ('TICKET_MANAGE','查看全部工单及待补偿','M3 管理视图，不绕过上报人和维修人员关系',TRUE)
ON CONFLICT(code) DO NOTHING;

INSERT INTO role_permission(role_id,permission_id)
SELECT r.id,p.id FROM rbac_role r JOIN
 (VALUES
  ('STUDENT','TICKET_REPORT'),('STUDENT','TICKET_READ'),
  ('TEACHER','TICKET_REPORT'),('TEACHER','TICKET_READ'),
  ('MAINTAINER','TICKET_READ'),('MAINTAINER','TICKET_REPAIR'),
  ('SYSTEM_ADMIN','TICKET_REPORT'),('SYSTEM_ADMIN','TICKET_READ'),
  ('SYSTEM_ADMIN','TICKET_DISPATCH'),('SYSTEM_ADMIN','TICKET_REPAIR'),
  ('SYSTEM_ADMIN','TICKET_MANAGE')
 ) grant_pair(role_code,permission_code) ON r.code=grant_pair.role_code
 JOIN rbac_permission p ON p.code=grant_pair.permission_code
WHERE r.built_in AND r.deleted_at IS NULL AND p.deleted_at IS NULL
 AND NOT EXISTS(SELECT 1 FROM role_permission rp WHERE rp.role_id=r.id AND rp.permission_id=p.id)
ON CONFLICT DO NOTHING;
