-- G2-05 / REQ-D-001、REQ-D-005：内置角色与权限、演示账号、系统配置初值。
--
-- 幂等要求（AGENTS.md R-04）：
--   ① 全部使用 ON CONFLICT DO NOTHING，重复执行不产生重复行；
--   ② 绝不覆盖业务数据——管理员改过的配置值（version > 1）和授权关系保持原样；
--   ③ 与业务数据分离：本文件只插入内置字典与演示账号，不插入任何预约/工单/申请。
--
-- 演示账号的口令仅为本地联调使用，不属于真实个人数据（R-27）；
-- 部署到 test/prod 前应由发布负责人替换或停用。

-- ==============================================================================
-- 1. 内置角色（REQ-D-001 要求至少六种；可再自定义新角色）
-- ==============================================================================
INSERT INTO rbac_role (code, name, description, built_in) VALUES
    ('SYSTEM_ADMIN',     '系统管理员',   '系统配置、角色与权限管理',       TRUE),
    ('ROOM_ADMIN',       '教室管理员',   '管理自习室与座位、开放时间',     TRUE),
    ('OPERATIONS_ADMIN', '运营管理员',   '查看统计与预约情况',             TRUE),
    ('STUDENT',          '学生',         '搜索与预约座位、报修、申请教室', TRUE),
    ('TEACHER',          '教师',         '预约整教室、审批学生申请',       TRUE),
    ('MAINTAINER',       '维修人员',     '处理派单与完工',                 TRUE)
ON CONFLICT (code) DO NOTHING;

-- ==============================================================================
-- 2. 权限码
--    取值来自各服务代码与 contracts/ 的实际引用；GAP-003 的完整冻结清单仍待 G2 产出。
-- ==============================================================================
INSERT INTO rbac_permission (code, name, description) VALUES
    ('SEAT_BOOK',                 '预约自习座位',       'M1 创建预约、取消预约'),
    ('SEAT_STATE_HISTORY_READ',   '查询座位状态追溯',   'M1 /seat-states/{id}/history'),
    ('ROOM_BOOKING_SUBMIT',       '提交整教室申请',     'M2 提交申请与撤销'),
    ('ROOM_BOOKING_APPROVE',      '审批整教室申请',     'M2 逐级审批通过/驳回'),
    ('FACILITY_ADMIN',            '物业管理员',         'M3 派单与改派'),
    ('SPACE_ADMIN',               '空间主数据维护',     'D-space 教室与座位写操作'),
    ('SYSTEM_CONFIG_WRITE',       '修改系统配置',       'D-identity PUT /configs/{key}'),
    ('STATISTICS_READ',           '查看运营统计',       'M1 /statistics/rooms')
ON CONFLICT (code) DO NOTHING;

-- ==============================================================================
-- 3. 角色 → 权限（同样幂等；已存在的绑定不重复插入）
-- ==============================================================================
INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
  FROM rbac_role r
  JOIN rbac_permission p ON p.code IN (
        'SYSTEM_CONFIG_WRITE', 'SEAT_STATE_HISTORY_READ', 'STATISTICS_READ',
        'ROOM_BOOKING_APPROVE', 'FACILITY_ADMIN', 'SPACE_ADMIN')
 WHERE r.code = 'SYSTEM_ADMIN'
   AND NOT EXISTS (SELECT 1 FROM role_permission rp
                    WHERE rp.role_id = r.id AND rp.permission_id = p.id AND rp.deleted_at IS NULL)
ON CONFLICT DO NOTHING;

INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
  FROM rbac_role r
  JOIN rbac_permission p ON p.code IN ('SPACE_ADMIN', 'SEAT_STATE_HISTORY_READ')
 WHERE r.code = 'ROOM_ADMIN'
   AND NOT EXISTS (SELECT 1 FROM role_permission rp
                    WHERE rp.role_id = r.id AND rp.permission_id = p.id AND rp.deleted_at IS NULL)
ON CONFLICT DO NOTHING;

INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
  FROM rbac_role r
  JOIN rbac_permission p ON p.code IN ('STATISTICS_READ', 'SEAT_STATE_HISTORY_READ')
 WHERE r.code = 'OPERATIONS_ADMIN'
   AND NOT EXISTS (SELECT 1 FROM role_permission rp
                    WHERE rp.role_id = r.id AND rp.permission_id = p.id AND rp.deleted_at IS NULL)
ON CONFLICT DO NOTHING;

INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
  FROM rbac_role r
  JOIN rbac_permission p ON p.code IN ('SEAT_BOOK', 'ROOM_BOOKING_SUBMIT')
 WHERE r.code = 'STUDENT'
   AND NOT EXISTS (SELECT 1 FROM role_permission rp
                    WHERE rp.role_id = r.id AND rp.permission_id = p.id AND rp.deleted_at IS NULL)
ON CONFLICT DO NOTHING;

INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
  FROM rbac_role r
  JOIN rbac_permission p ON p.code IN ('SEAT_BOOK', 'ROOM_BOOKING_SUBMIT', 'ROOM_BOOKING_APPROVE')
 WHERE r.code = 'TEACHER'
   AND NOT EXISTS (SELECT 1 FROM role_permission rp
                    WHERE rp.role_id = r.id AND rp.permission_id = p.id AND rp.deleted_at IS NULL)
ON CONFLICT DO NOTHING;

INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
  FROM rbac_role r
  JOIN rbac_permission p ON p.code IN ('FACILITY_ADMIN')
 WHERE r.code = 'MAINTAINER'
   AND NOT EXISTS (SELECT 1 FROM role_permission rp
                    WHERE rp.role_id = r.id AND rp.permission_id = p.id AND rp.deleted_at IS NULL)
ON CONFLICT DO NOTHING;

-- ==============================================================================
-- 4. 院系与演示账号
--    BCrypt(cost=10) 哈希；口令仅用于本地联调，不以明文存入任何表或日志。
-- ==============================================================================
INSERT INTO department (code, name) VALUES
    ('CS', '计算机科学与技术系'),
    ('MATH', '数学科学学院')
ON CONFLICT (code) DO NOTHING;

-- demo.student   / Demo#2026  → STUDENT（院系 CS）
-- demo.admin     / Admin#2026 → SYSTEM_ADMIN（无院系）
INSERT INTO app_user (username, password_hash, display_name, department_id)
SELECT 'demo.student',
       '$2a$10$3bjqRQ4Q8Y3ZE5Rb5h.oq.on0Zj1cbpl6p2.QW/W6g/HKJx539.i.',
       '演示学生',
       (SELECT id FROM department WHERE code = 'CS')
 WHERE NOT EXISTS (SELECT 1 FROM app_user WHERE username = 'demo.student');

INSERT INTO app_user (username, password_hash, display_name, department_id)
SELECT 'demo.admin',
       '$2a$10$XkKqgUB5FZhcKz11.ZBr0ue7EZnIPGZAmSjYzOZn42G8VOymfT30.',
       '演示管理员',
       NULL
 WHERE NOT EXISTS (SELECT 1 FROM app_user WHERE username = 'demo.admin');

INSERT INTO user_role (user_id, role_id)
SELECT u.id, r.id
  FROM app_user u, rbac_role r
 WHERE u.username = 'demo.student' AND r.code = 'STUDENT'
   AND NOT EXISTS (SELECT 1 FROM user_role ur
                    WHERE ur.user_id = u.id AND ur.role_id = r.id AND ur.deleted_at IS NULL)
ON CONFLICT DO NOTHING;

INSERT INTO user_role (user_id, role_id)
SELECT u.id, r.id
  FROM app_user u, rbac_role r
 WHERE u.username = 'demo.admin' AND r.code = 'SYSTEM_ADMIN'
   AND NOT EXISTS (SELECT 1 FROM user_role ur
                    WHERE ur.user_id = u.id AND ur.role_id = r.id AND ur.deleted_at IS NULL)
ON CONFLICT DO NOTHING;

-- ==============================================================================
-- 5. 系统配置初值（docs/02 §3.5 已约定的键）
--    只在不存在时插入：管理员改过的值（version > 1）不会被重置。
-- ==============================================================================
INSERT INTO system_config (config_key, config_value) VALUES
    ('m1.booking.max-hours',           '4'::jsonb),
    ('m1.checkin.window-minutes',      '15'::jsonb),
    ('m1.remind.before-minutes',       '15'::jsonb),
    ('m1.remind.grace-minutes',        '10'::jsonb),
    ('m1.violation.limit',             '3'::jsonb),
    ('m2.approval.timeout-minutes',    '1440'::jsonb),
    ('m3.dispatch.timeout-minutes',    '120'::jsonb),
    ('m3.repair.timeout-minutes',      '480'::jsonb)
ON CONFLICT (config_key) DO NOTHING;
