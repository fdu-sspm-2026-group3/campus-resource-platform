-- 新申请保存已核实的空间名称。旧申请和已入队通知保留原始数据。
ALTER TABLE room_booking ADD COLUMN IF NOT EXISTS room_name_snapshot text;
