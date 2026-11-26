# 通知 SMTP 敏感信息断言修复

TASK-REQ-D-013-SMTP-ASSERTION；REQ-D-013、REQ-D-017，2026-11-26。
复用独立树 `/private/tmp/csp-notify-scheduled-at`，
分支 `feature/REQ-D-015-scheduled-at-trace`，
无冲突快进到主指定基线 `bf0e16049d38b7d7395f4757da2472fdba4d66a6`。
用户指定本轮提交顺序为 `test(d-notify)` → `docs(docs)`；
只修测试，无生产代码、接口契约、迁移、共享文档或云变更。
已核对 AGENTS、docs09/10/11 与通知测试、Clock、SMTP 错误脱敏实现。

主运行日志 `/private/tmp/csp-closeout-v045-resume-it.log:18589` 显示，
`req_d_013_autoConsumesPreferenceAndFailureFallsBackWithTrace` 对整个
`attempts.toString()` 禁止出现 `451`，误将合法时间
`2026-11-26T02:03:15.451004Z` 识别为 SMTP 原始回复泄漏。
实际错误字段为 `SMTP投递失败`，不是服务泄漏了原始回复。
本轮不处理其他用例的 PostgreSQL SSL 连接波动。

方案是在该用例注入固定 Clock，确定性返回上述合法微秒时间，
逐条检查尝试的 `error`，并检查消息 `subject`、`body`、`lastError`。
每个字段仍严格禁止 `recipient32`、`example.invalid`、`451`；
不删除敏感字符串、不跳过用例、不修改 SMTP 错误脱敏或业务投递逻辑。
备选改掉敏感字符串或等待系统时钟随机复现会丢失禁泄漏能力或确定性，未采用。

原 EMAIL 失败、LOG 成功、尝试数为 2 的断言全部保留，
增加 HTTP 202 和失败错误精确为 `SMTP投递失败` 的断言。
两次尝试的 `attemptedAt` 都必须精确等于固定时间，
证明字段合法且本例确实包含导致原误报的 `451004`。
其他六个 SMTP 用例继续使用系统时钟，每例前重置时间夹具。

| 验证阶段 | 实际结果 |
|---|---|
| 固定 Clock，保留原整个响应断言 | 1 项，1 Failure、0 Error/Skip；仅因合法时间中的 `451` 失败 |
| 字段断言修正后 `SmtpDeliveryTest` | 7 项，0 Failure/Error/Skip，BUILD SUCCESS |
| 测试提交 | `a025b9cbd1a471f2b1355dda135967b0e858e45b`，仅 1 份测试，39 增、1 删 |

红阶段 diff 单独保存在仓库外
`/private/tmp/csp-notify-smtp-assertion-red.patch`，
真实运行日志为 `/private/tmp/csp-notify-smtp-assertion-red.log`；
绿色日志为 `/private/tmp/csp-notify-smtp-assertion-green.log`。
按用户本轮要求合为一个测试修正提交，不增加生产 `fix` 提交。
normal Husky 校验，单 scope、有效变更 40 行。

验证入口复用现有 `make test`，外置操作层
`/private/tmp/csp-notify-smtp-assertion-tools.mk`：
`notify-smtp-assertion-red` 与 `notify-smtp-assertion-green`。
Java17、Maven Wrapper、Testcontainers PostgreSQL16、回环真实 SMTP sink；
Maven 临时目录参数均显式指向 `/private/tmp`。
未重复全 notify、29 项排期回归或云验收；本轮无 Go/前端改动，不触发新 UCG Run。

v045 新消息排期私工具独立保留在
`/private/tmp/csp-notify-v045-schedule-acceptance/notify-cloud.mk`。
本轮仍为 PREPARED_NOT_EXECUTED；未 SSH、未云调用、未持 deploy.lock。
后续执行必须由用户给定固定 runtime SHA 和 source root。
past/current 期望 SENT；未来契约状态为 SCHEDULED，finally 取消为 CANCELLED。
比较每条消息请求原始 scheduledAt，不从响应自身生成预期。
只发本人8的显式 LOG，偏好保存后核对不变、无需 PUT；
共享锁非阻塞 busy 即退出，私有证据目录700/文件600。
当前提交不代表 v045 云排期验收通过。
