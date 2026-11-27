-- 新模板供新预约使用；独立模板码避免修改管理员编辑或历史待发载荷。
INSERT INTO notify_template (code, name, subject, body, variables) VALUES
('SEAT_REMIND_BEFORE_DEADLINE',
 '座位开始前与截止提醒',
 '【自习座位】${roomName} 即将开始，请于 ${checkinDeadline} 前签到',
 '您预约的 ${roomName} 座位 ${seatNo}，时段 ${timeFrom}–${timeTo}。请到教室输入屏幕签到码，' ||
 '并于 ${checkinDeadline} 前完成签到（北京时间），逾期将取消预约并记录违约。',
 '["roomName","seatNo","timeFrom","timeTo","checkinDeadline"]'::jsonb),
('SEAT_REMIND_GRACE_DEADLINE',
 '座位已开始与截止提醒',
 '【自习座位】预约已开始，请于 ${checkinDeadline} 前签到',
 '您预约的 ${roomName} 座位 ${seatNo}，时段 ${timeFrom}–${timeTo} 已开始。' ||
 '请于 ${checkinDeadline} 前完成签到（北京时间），逾期将取消预约并记录违约。',
 '["roomName","seatNo","timeFrom","timeTo","checkinDeadline"]'::jsonb)
ON CONFLICT (code) DO NOTHING;
