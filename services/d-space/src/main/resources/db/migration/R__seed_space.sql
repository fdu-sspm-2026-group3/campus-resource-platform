-- ==============================================================================
--  D-space 种子：示例自习室、座位与开放时段
--
--  依据：docs/10 的 G1-05 块；REQ-D-007/008/009/010、
--        REQ-M1-001/002/012（可见性、插座标记、搜索）、
--        REQ-P-022（空库一次性重放）、REQ-P-023（幂等种子）、AGENTS.md R-04。
--
--  为什么需要这份种子：
--    在此之前 d-space 只有表结构、没有任何数据，全栈起来后 M1 搜索返回空集，
--    前端与期末演示都没有可操作的对象。种子只提供"开箱即可搜索"的最小数据集。
--
--  幂等（R-04）：全部以 NOT EXISTS 保护，重复执行不新增任何行。
--  不覆盖业务数据：存在性判断不看 deleted_at，因此被管理员注销/停用的记录
--    不会被种子"复活"，被改过的容量、楼层、开放时间也不会被重置。
--
--  与 d-identity 的关系：院系由 D-identity 拥有，此处不建跨库外键（R-05）。
--    department_id 取值与 R__seed_identity.sql 的 department.code 对应：
--      CS -> 1，MATH -> 2；未关联院系用校级 visibility=CAMPUS 表达。
-- ==============================================================================

-- ------------------------------------------------------------------------------
-- 1. 示例自习室
--    floor 必须显式给出：M1 搜索在 floor 为空时返回 503，不从 location 猜测（GAP-034）。
--    同时提供一间校级（CAMPUS）与一间院系专属（DEPARTMENT），
--    使 REQ-M1-001 的可见性过滤在演示时可见效果。
-- ------------------------------------------------------------------------------
INSERT INTO room (name, location, department_id, capacity, active, floor, visibility, created_at, updated_at)
SELECT v.name, v.location, v.department_id, v.capacity, TRUE, v.floor, v.visibility, now(), now()
  FROM (VALUES
        ('图书馆一层自习室', '图书馆1层', 1, 120, 1, 'CAMPUS'),
        ('3 号楼 201',       '3号楼2层',   1,  60, 2, 'CAMPUS'),
        ('计算机学院自习室',  '计算中心3层', 1,  40, 3, 'DEPARTMENT')
       ) AS v(name, location, department_id, capacity, floor, visibility)
 WHERE NOT EXISTS (SELECT 1 FROM room r WHERE r.name = v.name AND r.location = v.location);

-- ------------------------------------------------------------------------------
-- 2. 座位
--    三种 power_socket_type 都要有：REQ-D-009 / REQ-M1-012 的插座筛选
--    需要可验证的样本，否则前端筛选等于无从演示。
--    唯一键 uq_seat_room_no(room_id, seat_no) 含软删除记录，
--    因此 ON CONFLICT DO NOTHING 既幂等，也不会复用已注销的座位编号。
-- ------------------------------------------------------------------------------
INSERT INTO seat (room_id, seat_no, power_socket_type, active, created_at, updated_at)
SELECT r.id, v.seat_no, v.socket, TRUE, now(), now()
  FROM room r
  JOIN (VALUES
        ('图书馆一层自习室', 'A01', 'FIXED'),
        ('图书馆一层自习室', 'A02', 'FIXED'),
        ('图书馆一层自习室', 'A03', 'RAIL'),
        ('图书馆一层自习室', 'A04', 'NONE'),
        ('3 号楼 201',       'A01', 'FIXED'),
        ('3 号楼 201',       'A02', 'RAIL'),
        ('3 号楼 201',       'A03', 'NONE'),
        ('计算机学院自习室',  'A01', 'RAIL'),
        ('计算机学院自习室',  'A02', 'NONE')
       ) AS v(room_name, seat_no, socket) ON v.room_name = r.name
ON CONFLICT (room_id, seat_no) DO NOTHING;

-- ------------------------------------------------------------------------------
-- 3. 每周开放时段（08:00–22:00，七天）
--    day_of_week 用 ISO 编号 1–7（周一=1），与 SpaceOpeningService 的取值一致。
--    1290 分钟 = 21:30；此处用 480–1320 = 08:00–22:00。
--    七天全开：否则演示时任选一个日期都可能正好关门（409 SEAT_OUT_OF_OPEN_WINDOW）。
--    uq_weekly_window_live 是部分唯一索引（WHERE deleted_at IS NULL），
--    不能直接作为 ON CONFLICT 目标，故用 NOT EXISTS 保护。
-- ------------------------------------------------------------------------------
INSERT INTO room_weekly_open_window (room_id, day_of_week, start_minute, end_minute, created_at, updated_at)
SELECT r.id, d.day_of_week, 480, 1320, now(), now()
  FROM room r
  JOIN (VALUES ('图书馆一层自习室'), ('3 号楼 201'), ('计算机学院自习室')) AS v(room_name)
    ON v.room_name = r.name
 CROSS JOIN (VALUES (1),(2),(3),(4),(5),(6),(7)) AS d(day_of_week)
 WHERE NOT EXISTS (
        SELECT 1 FROM room_weekly_open_window w
         WHERE w.room_id = r.id AND w.day_of_week = d.day_of_week
           AND w.start_minute = 480 AND w.end_minute = 1320 AND w.deleted_at IS NULL
       );
