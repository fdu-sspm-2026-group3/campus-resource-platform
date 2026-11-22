-- REQ-D-014 / GAP-058：模板变量及收件人职责见 contracts/d-notify.v1.yaml。
-- 新增 repeatable，避免改写已合并的模板种子；保留管理员的编辑和停用状态。
INSERT INTO notify_template (code, name, subject, body, variables) VALUES

('TICKET_ASSIGNED',
 '维修人员派单通知',
 '【报修】工单 ${ticketNo} 待维修',
 '工单 ${ticketNo} 已派单给您，故障位置：${room}，故障类别：${category}。请查看工单并及时处理。',
 '["ticketNo","room","category"]'::jsonb),

('TICKET_ACCEPTANCE_RESULT',
 '报修验收结果通知',
 '【报修】工单 ${ticketNo} 验收结果',
 '您上报的工单 ${ticketNo} 验收结果：${result}。说明：${reason}。',
 '["ticketNo","result","reason"]'::jsonb)

ON CONFLICT (code) DO NOTHING;
