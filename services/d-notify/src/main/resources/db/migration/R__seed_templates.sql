-- ==============================================================================
--  D-notify 种子：通知模板清单
--
--  依据：docs/02-跨模块接口契约.md §5.3「已约定模板码」
--        REQ-D-014（模板管理）、AGENTS.md R-04（种子必须幂等）
--
--  幂等：ON CONFLICT (code) DO NOTHING —— 重复执行不产生重复行，
--        也不覆盖已被管理端修改过的模板（REQ-D-023）。
--
--  ★ 模板码是契约的一部分：新增模板码需同步更新本文件、docs/02 §5.3
--    与 contracts/d-notify.v1.yaml，并通知使用方。
-- ==============================================================================

INSERT INTO notify_template (code, name, subject, body, variables) VALUES

-- ---------------------------------------------------------------------------
-- M1 自习座位预约
-- ---------------------------------------------------------------------------
('SEAT_REMIND_BEFORE',
 '座位开始前提醒',
 '【自习座位】${roomName} ${timeFrom} 即将开始',
 '您预约的座位 ${seatNo} 将于 ${timeFrom} 开始使用，请在 ${timeTo} 前完成使用。',
 '["roomName","seatNo","timeFrom","timeTo"]'::jsonb),

('SEAT_REMIND_GRACE',
 '座位签到宽限提醒',
 '【自习座位】请在 10 分钟内签到',
 '您预约的座位 ${seatNo}（${roomName}，${timeFrom}–${timeTo}）已开始，请于开始后 10 分钟内完成签到，否则将被取消并记一次违约。',
 '["roomName","seatNo","timeFrom","timeTo"]'::jsonb),

('SEAT_VIOLATED',
 '座位违约通知',
 '【自习座位】预约已被取消并记违约',
 '因未在规定时间内签到，您在 ${roomName} 的座位 ${seatNo}（${timeFrom} 开始）已被取消，'
 '并记录一次违约。',
 '["roomName","seatNo","timeFrom"]'::jsonb),

('SEAT_BLOCKED_NOTICE',
 '座位下架通知',
 '【自习座位】${roomName} 暂停开放',
 '${roomName} 因${reason}暂停开放（来源：${blockSource}），您在此教室的预约将不再生效，请重新选择自习室。',
 '["roomName","reason","blockSource"]'::jsonb),

-- ---------------------------------------------------------------------------
-- M2 整教室预约与审批
-- ---------------------------------------------------------------------------
('ROOM_BOOKING_SUBMITTED',
 '整教室申请已提交',
 '【教室预约】申请已提交，等待审批',
 '您对 ${roomName} 的预约申请（${timeFrom}–${timeTo}）已提交，'
 '当前审批人：${currentApprover}。',
 '["roomName","timeFrom","timeTo","currentApprover"]'::jsonb),

('ROOM_BOOKING_APPROVED',
 '整教室申请已通过',
 '【教室预约】申请已通过',
 '您对 ${roomName} 的预约申请（${timeFrom}–${timeTo}）已审批通过。',
 '["roomName","timeFrom","timeTo"]'::jsonb),

('ROOM_BOOKING_REJECTED',
 '整教室申请被驳回',
 '【教室预约】申请被驳回',
 '您对 ${roomName} 的预约申请已被驳回，原因：${reason}。',
 '["roomName","reason"]'::jsonb),

('ROOM_BOOKING_EXPIRED',
 '整教室申请超时撤销',
 '【教室预约】申请已超时撤销',
 '您对 ${roomName} 的预约申请（${timeFrom}–${timeTo}）因超时未处理已自动撤销。',
 '["roomName","timeFrom","timeTo"]'::jsonb),

-- ---------------------------------------------------------------------------
-- M3 物业报修工单
-- ---------------------------------------------------------------------------
('TICKET_DISPATCHED',
 '报修工单已派单',
 '【报修】工单 ${ticketNo} 已派单',
 '您上报的故障（${location}，${category}）已派单给维修人员，工单号 ${ticketNo}。',
 '["ticketNo","location","category"]'::jsonb),

('TICKET_ESCALATED',
 '报修工单已升级',
 '【报修】工单 ${ticketNo} 已升级',
 '工单 ${ticketNo} 因${reason}已升级至 ${level} 级处理。',
 '["ticketNo","level","reason"]'::jsonb),

('TICKET_ACCEPTED',
 '报修工单已验收',
 '【报修】工单 ${ticketNo} 已验收',
 '工单 ${ticketNo} 已验收通过，感谢您的评价（${rating} 星）。',
 '["ticketNo","rating"]'::jsonb)

ON CONFLICT (code) DO NOTHING;
