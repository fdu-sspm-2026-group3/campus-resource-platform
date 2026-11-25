-- M2 supplies the recipient and raw event values; preserve existing admin changes.
INSERT INTO notify_template(code,name,subject,body,variables) VALUES (
    'M2_WORKFLOW_EVENT',
    '教室预约工作流事件',
    '【教室预约】申请 ${bookingId} 状态更新',
    '申请 ${bookingId}，教室 ${roomId}。事件：${action}，状态：${status}，当前级别：${level}。' ||
    '预约时间：${timeFrom} 至 ${timeTo}。请在教室预约页面查看详情。',
    '["bookingId","roomId","action","status","level","timeFrom","timeTo"]'::jsonb
) ON CONFLICT(code) DO NOTHING;
