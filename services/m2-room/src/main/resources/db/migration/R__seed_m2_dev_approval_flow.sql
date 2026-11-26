-- G2-15-M3 / REQ-M2-003：仅为显式启用的 dev 教室初始化单级流程。
-- ID 必须先经 D-space / D-identity HTTP 核实，本库不跨服务查表。
DO $$
DECLARE
    room_text TEXT := '${m2DemoRoomId}';
    approver_text TEXT := '${m2DemoApproverId}';
    demo_room_id BIGINT;
    demo_approver_id BIGINT;
    new_flow_id BIGINT;
BEGIN
    IF right(current_database(), 4) <> '_dev' THEN
        RETURN;
    END IF;
    -- 先检查格式，再转换数值；无效或未设置的配置不能产生半条流程。
    IF room_text !~ '^[1-9][0-9]{0,18}$' OR approver_text !~ '^[1-9][0-9]{0,18}$' THEN
        RETURN;
    END IF;
    IF room_text::NUMERIC > 9223372036854775807 OR approver_text::NUMERIC > 9223372036854775807 THEN
        RETURN;
    END IF;
    demo_room_id := room_text::BIGINT;
    demo_approver_id := approver_text::BIGINT;

    -- 与并发配置写入串行，避免“无历史”检查后又插入管理员流程。
    LOCK TABLE approval_flow_version IN SHARE ROW EXCLUSIVE MODE;
    -- 停用和软删除也属于历史，不能被演示 seed 重新激活或补写节点。
    IF EXISTS (SELECT 1 FROM approval_flow_version WHERE room_id = demo_room_id) THEN
        RETURN;
    END IF;

    INSERT INTO approval_flow_version (room_id, version_no, is_active)
    VALUES (demo_room_id, 1, TRUE)
    ON CONFLICT (room_id, version_no) DO NOTHING
    RETURNING id INTO new_flow_id;

    IF new_flow_id IS NOT NULL THEN
        -- 两次写入处于同一事务；节点失败必须回滚流程，不吞掉错误。
        INSERT INTO approval_flow_node (flow_version_id, level, approver_user_id)
        VALUES (new_flow_id, 1, demo_approver_id);
    END IF;
END $$;
