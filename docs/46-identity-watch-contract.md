# 身份凭据续期与常驻 watch 契约

用户授权在本 infra 分支修复长期凭据刷新，不修改主代理已更新的 Compose 或
cloud_config 业务字段。已确认字段为：

- M1：`D_IDENTITY_AUDIT_TOKEN`、`M1_CHECKIN_CONFIG_TOKEN`、`D_NOTIFY_M1_TOKEN`。
- M3：`M3_SERVICE_TOKEN`、`D_NOTIFY_M3_TOKEN`、`M3_IDENTITY_SERVICE_TOKEN`。

renew/watch 以同一服务登录返回的 token 原子更新该服务全部用途；revoke 清空全部
用途但保留其他服务。apply 必须要求全部用途存在且一致，并移除进程旧 token，
使用受限 overlay 文件。保留实际 HTTP 登录、主体核验、到期前刷新与失败可见。

常驻方式选 systemd user service，非 root；dev/test/prod 分开，服务名中包含环境和
消费服务。备选系统级 root service 会扩大秘密读取范围，故不采用。
单位文件只引用受限 JSON 配置的路径；实际凭据/token 从0600文件读取，不把 token
值写入 ExecStart、Environment、unit 或命令行。

配置文件与全部秘密位于仓库外当前用户0700目录，必须有对应环境路径段。unit
准备是可审阅结果，不自动安装/启动。通过独立 Make 目标显式安装用户 unit、
daemon-reload、enable --now；主代理实施。
持久工作区路径必须稳定，用户 manager 的开机持续运行条件由主代理管理。
生产 watch 可以刷新受限 token 文件，自动重建生产容器仍禁止，需人工批准已有 apply。

提交顺序：contract(infra) → test(ci)（HTTP renew/revoke、apply缺失与旧值、unit边界红）
→ fix(ci)（字段统一）→ feat(ci)（user unit准备、运行与显式安装）
→ docs(docs)（实际Make测试与主代理命令）。每块独立、单scope、≤400代码行。
