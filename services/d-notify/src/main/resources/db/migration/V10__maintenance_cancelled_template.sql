INSERT INTO notify_template (code,name,subject,body,variables)
VALUES ('SEAT_MAINTENANCE_CANCELLED','维修取消预约',
    '【自习座位】${roomName} 维修，预约已取消',
    '${roomName} 因${reason}暂停使用（来源：${blockSource}），受影响的座位预约已取消，不计违约。请重新选择可用自习室；维修结束不会自动恢复原预约。',
    '["roomName","reason","blockSource"]'::jsonb)
ON CONFLICT (code) DO NOTHING;
