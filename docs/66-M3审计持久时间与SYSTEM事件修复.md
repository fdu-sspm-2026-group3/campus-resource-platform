# REQ-M3-009 审计持久时间与 SYSTEM 事件修复

2026-11-26；独立分支 `feature/REQ-M3-009-audit-persisted-time`，
工作树 `/private/tmp/csp-m3-audit-persisted-time`，基线 `8acacaa`。
对应 docs/10 的 G3-30；沿用用户持续收尾与本次明确修复授权。
仅修改 M3 审计实现、独立测试、M3 契约说明和本报告。
不新增权限、路由、依赖或迁移，不修改已合迁移，不部署或推送。

## 云事实与根因

固定运行版本为 `ce9b6eba87f9b72cea5b4b385e53e5b5094f4315`。
独立 room6/7、ticket4；匹配、人工改派、两阶段自然升级、返修、验收、
评分及维护来源释放完成。8条通知均 SENT/LOG，本人 inbox、已读与非相关方拒绝通过。
中央审计在原120秒预算结束，9/11，runner 退出1并完成阈值/偏好恢复及锁释放。
未重复运行云生命周期，不碰 room1/4 或 M1 全局配置。

缺失事件 `m3-ticket:transition:19/21` 均为 `TICKET_ESCALATE`。
09:42只读快照：前者 audit-outbox id26、DEAD、attempts8；
后者 id28、PENDING、attempts5。公开 lastError 为集中审计未可靠接收。
M3 全局 `NON_NULL` 序列化省略 SYSTEM 必填 `actorId:null`；
本地现有 Jackson 与实际 identity AuditInput 解析器复现400 `INVALID_ARGUMENT`，
显式 null 可解析。公开云接口没有原始拒绝HTTP码，不能把本地拒绝码称为云响应实录。

已到达的9条审计与对应持久事实均不精确相等。精确 Fraction 比较，
以下差值为 audit occurredAt 减去持久流转/评价时间：

| eventId 后缀 | action | 差值 |
|---|---|---:|
| transition:16 | REPORT | +381ns |
| transition:17 | DISPATCH | -446ns |
| transition:18 | REASSIGN | -489ns |
| transition:20 | START | -42ns |
| transition:22 | COMPLETE | -310ns |
| transition:23 | REJECT | +367ns |
| transition:24 | COMPLETE | +348ns |
| transition:25 | ACCEPT | +154ns |
| rating:1 | RATED | +363ns |

例如 event16 audit `2026-11-26T00:33:42.033673381Z`，
timeline `2026-11-26T08:33:42.033673+08:00`；
rating1 audit `2026-11-26T01:39:21.032876363Z`，
持久评价重放 `2026-11-26T09:39:21.032876+08:00`。
原因是审计使用写入前纳秒 `now`，PG 行为微秒；PG也会四舍五入，
因此不能截微秒、放宽容差或把该差异归为客户端解析问题。

## 小步提交与验证

`5ceb8ac` 契约澄清既有精确对应与必填 null；静态契约检查通过，无破坏性schema变化。
`52f4c6c` 独立178行真实 PG/HTTP 回归：
纳秒 Clock、Testcontainers PostgreSQL、签名JWT、真实审计HTTP；
3 tests、3 failures、0 errors、0 skipped，失败为两种持久时间差异和缺失actorId。
首轮短幂等键夹具失败不计业务红，已在测试提交前修正并重新实际复现。
`55cfa3e` 仅 TicketAuditService，16增/6删：
流转取已读持久 `occurred_at`，评价按自身id与ticket读 `created_at`，
调度时间仍用业务Clock；审计ObjectNode显式保留 `actorId:null`。
原3项测试不修改即全绿，12.567秒；未对精度比较设置容差。
最初实现误把 JDBC queryForMap 的 Timestamp 转成 OffsetDateTime，
已按实际类型修正，错误运行保留在工作记录中，不计绿。

一次 M3 模块 verify：180 tests、0 failures/errors/skipped，
Maven exit0、BUILD SUCCESS、1分58秒。容器关闭后的后台扫描有连接告警；
Surefire提示 System.exit(0) 后30秒结束未退出fork。不得把这些日志隐藏，
也不把它们算作测试断言失败。提交门禁C-01/02/03/04/08/09全部通过。
未运行全仓verify；Java变更不属于本轮UCG Go/前端触发范围。

仓库外入口 `/private/tmp/csp-m3-v044-acceptance/development.mk`：
`m3-audit-red` / `m3-audit-green` / `m3-audit-module` /
`m3-audit-contract` / `m3-audit-commits`；复用仓库Make目标，不修改Makefile。
本地日志 `audit-red.log`、`audit-green.log`、`audit-module.log` 位于同私有目录。
云私有证据 `/var/lib/csp/test/m3-v044-acceptance/final-evidence.json`、
`http.ndjson`、`state.json`、`time-comparison.json`；不提交凭据或原业务响应。

## 历史范围与新运行验收

本修复只影响新事件，不回填或改写已存审计快照。
旧19/21属于 audit-outbox，不能调用业务 `/outbox/{id}:retry` 冒领。
公开 `/audit-outbox/{id}:retry` 保留原eventId/requestId/payload，
dispatcher发送固定payload；旧快照缺actorId时，单纯重排不会因本修复变合法。
原9条已接收审计的时间也保持历史内容，不能重新制造同eventId或直接改库。
两条旧死信范围明确保留为已知未恢复项，不宣称历史审计11/11。

新runtime由主固定后，等待明确串行执行信号：
先只读旧ticket4的审计/来源回收事实，再用独立最小新事件验证SYSTEM审计、
新transition/rating的持久精确时间；不重跑整小时生命周期或延长失败预算。
长等待业务DEAD恢复仍PENDING，本runner未验新M2来源与M3共存；
主报告的独立M2booking18来源验证不能归为本runner完成。
首次业务HTTP回执本身的纳秒/重放微秒差异尚未修复，本块仅修集中审计。
