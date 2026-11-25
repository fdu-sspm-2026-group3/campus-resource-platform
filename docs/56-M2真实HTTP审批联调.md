# M2 真实 HTTP 审批联调

TASK-X-011-APPROVAL-E2E，REQ-X-011、REQ-M2-003/005/007/009。
基线 5ffc952，工作树 /private/tmp/csp-approval-e2e，
分支 feature/REQ-X-011-approval-e2e。用户于 2026-11-25 授权持续实施，
逐块红测试、实现、文档提交，正常钩子、单 scope、有效变更不超过400行。
沿用已阅读 AGENTS、docs/09/10/11、ADR-0002；不重复要求块确认。

仅写 tests/e2e/workflow_http.py、tests/e2e 新测试/mk、本 docs/56-*。
不改服务、契约、Makefile、基础设施或其他代理写集，不 push/deploy/派代理。
主线程负责整合后全仓 verify、云账号、真实云运行和故障/重启。
当前工具没有 send_input，通过本文件及会话同步。

## 预先提交序列与选择

1 docs：登记任务、边界与已知接线风险。
2 test(repo)：受限账号、云端点及旧批准撤销语义红测试。
3 feat(repo)：真实身份预检、可配置端点、旧取消链修正。
4 test(repo)：多级匹配/快照、取消链、durable claim 冲突红测试。
5 feat(repo)：公开 HTTP 场景编排，分别小块提交。
6 test(repo)：通知 inbox、集中审计、真实超时红测试。
7 feat(repo)：异步事件对账及可选真实等待，分别小块提交。
8 docs：真实红绿统计、候选 SHA、运行配置与未运行项。

采用 Python 标准库 loopback HTTP server 验证脚本请求、断言和编排；
服务验收仅来自独立运行的真实 HTTP suite。备选直接 mock Workflow.call
容易绕过 URL、认证和 HTTP 状态断言，因此不采用。没有数据库或契约变更。
本地脚本测试通过不能代替云上 M1/M2/D-* 的行为验收。

## 待主线程协调

- 当前 M2 ApprovalRuleSelector 在存在规则时强制读取 room.type，缺失即503，
  ANY 规则也无法运行。首选 D-space 提供方和 consumer 返回真实类型。
  最小兼容备选：仅 ANY 类型规则可在缺字段时参与匹配，精确类型规则仍需
  真实字段并失败关闭；不要填造 CLASSROOM。该服务修正超出本任务写集。
  legacy 教室流程可临时运行旧单级场景，但不能据此宣称多级通过。
- WorkflowEventDispatcher.send 用 isIntegralNumber 校验通知 messageId，
  D-notify 契约为字符串 ntf_*。请 M2 owner 按实际契约修正并补服务红测试。
  本任务通过通知对账和补偿查询暴露未确认的 outbox，不改服务掩盖问题。
- 账号文件追加 approver1/approver2（username/password），账号彼此不同且
  不同于 admin/student/maintainer；普通审批人须当前 ROOM_BOOKING_APPROVE，
  不具备 IDENTITY_MANAGE。文件沿用外部目录0700、文件0600/0400及禁止symlink。
- M2 服务调用通知、审计、subject授权及 M1 仍使用 M2_SERVICE_TOKEN，
  发行权限和环境注入由主线程负责。

尚未执行：脚本红绿测试、云 HTTP、真实超时、fault/restart、全仓 verify。
