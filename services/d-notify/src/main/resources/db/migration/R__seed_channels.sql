-- ==============================================================================
--  D-notify 种子：渠道配置
--
--  依据：REQ-D-013（渠道优先级）、REQ-D-017（降级不阻断）、
--        ADR-0003（通知渠道落地方式）、AGENTS.md R-04（种子幂等）
--
--  为什么需要这份种子：
--    没有它 GET /channels 只能返回空数组，调用方无法知道该传哪个 channel，
--    契约 §channels 规定的「返回启用状态与优先级」形同虚设。
--
--  优先级数值越小越优先。LOG 排第一是因为它在任何环境都可用，
--  保证"通知能力始终存在"——这是 G3-04 交付时定下的降级基线。
--
--  ★ 表里的 enabled 表示"运维配置是否打开"；GET /channels 返回时还要
--    与"该渠道是否有实现"取交集。EMAIL / WECHAT 目前没有实现，
--    即使这里 enabled = TRUE 也会被报告为不可用，避免调用方选了一个
--    注定返回 CHANNEL_UNAVAILABLE 的渠道。
--
--  幂等：ON CONFLICT (code) DO NOTHING —— 重复执行不新增，
--        也不覆盖运维改过的优先级或开关（R-04）。
-- ==============================================================================

INSERT INTO notify_channel_config (code, enabled, priority, config) VALUES
    ('LOG',    TRUE, 10, '{}'::jsonb),
    ('EMAIL',  TRUE, 20, '{}'::jsonb),
    ('WECHAT', FALSE, 30, '{}'::jsonb)
ON CONFLICT (code) DO NOTHING;
