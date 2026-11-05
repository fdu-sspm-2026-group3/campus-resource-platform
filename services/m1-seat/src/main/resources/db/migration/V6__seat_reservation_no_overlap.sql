-- 缺陷 A（docs/14 §8.1 第 9 条 / REQ-M1-004）：把"同一座位同一时段只能有一条
-- 有效预约"从"靠每个写路径记得加 advisory lock"变成数据库自己拒绝。
--
-- 之前只有 idx_seat_reservation_seat_time 普通索引，重叠写入能否成功取决于
-- 调用方是否获取了 pg_advisory_xact_lock(7102, roomId)。注释要求"所有未来的
-- 阻断写入者都要拿这把锁"，但注释不是强制力。
--
-- 约束只在 RESERVED / CHECKED_IN 上生效：COMPLETED / CANCELLED / VIOLATED
-- 是历史记录，允许与后来的有效预约重叠。
-- 区间用 [) 左闭右开，与业务语义一致——首尾相接（14:00-16:00 与 16:00-18:00）不算重叠。

-- btree_gist 让 seat_id 的等值比较能和 tstzrange 的 && 放进同一个 GiST 索引。
-- PostgreSQL 13+ 起是 trusted extension，库 owner 即可安装。
CREATE EXTENSION IF NOT EXISTS btree_gist;

-- 幂等（R-03）：ADD CONSTRAINT 没有 IF NOT EXISTS，用目录检查保护。
-- 若库中已存在重叠数据，本迁移会显式失败而不是静默丢弃历史。
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
         WHERE conname = 'ex_seat_reservation_no_overlap'
           AND conrelid = 'seat_reservation'::regclass
    ) THEN
        ALTER TABLE seat_reservation
            ADD CONSTRAINT ex_seat_reservation_no_overlap
            EXCLUDE USING gist (
                seat_id WITH =,
                tstzrange(time_from, time_to, '[)') WITH &&
            )
            WHERE (status IN ('RESERVED', 'CHECKED_IN'));
    END IF;
END
$$;
