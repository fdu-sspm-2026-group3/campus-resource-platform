# m3-ticket —— M3 物业报修工单

2026-11-27产品体验增量：本人列表支持related/assigned/reported，分页前限定队列；
详情返回已保存rating，验收后已评价展示为只读，不继续提供新评分提交。
`GET /tickets/{id}/participants`沿用当前在线授权和详情相关方范围，只解析
上报人与当前维修人的姓名；可信身份HTTP故障独立降级为namesAvailable=false。
不公开联系方式或全量目录，不将当前姓名当作历史快照。页面有维修队列、
返修/验收/评价步骤、中文时间线和独立详情，部署状态见docs82。

| 项 | 内容 |
|---|---|
| Owner | **G3 / P5** |
| 契约 | [`contracts/m3-ticket.v1.yaml`](../../contracts/m3-ticket.v1.yaml)（**唯一真源**，AGENTS.md R-08） |
| 基础路径 | `/api/m3/v1` |
| 数据库 | `db_m3_<env>`（**只能访问本库**，AGENTS.md R-05） |
| 端口（宿主机） | dev `18083` ｜ test `28083` ｜ prod `38083` |
| 容器内端口 | `8080` |
| 迁移脚本 | [`src/main/resources/db/migration/`](src/main/resources/db/migration/) |

## 本服务负责的接口

上报 / 派单 / 流转 / 评价

### 收尾管理能力（V8）

`GET /repairers`、`PUT /repairers/{userId}` 维护维修人的类别/roomId覆盖，
管理操作需当前 `TICKET_MANAGE`。真实主体 ID 来自身份管理，启用与候选推荐通过
HTTP authorizeSubject 核对当前 `TICKET_REPAIR`；失败拒绝保存/推荐，不凭角色放行。
`GET /tickets/{id}/candidates` 提供交集推荐，`POST /tickets/{id}:auto-dispatch`
仅在明确请求且唯一候选时派单，空集合/歧义409。原人工派单兼容。

每次实际业务写入同事务入集中审计待发，后台以 m3-ticket 服务身份上报；
`M3_IDENTITY_SERVICE_TOKEN` 需当前 `IDENTITY_AUTHORIZE_ANY` 和 `AUDIT_SUBMIT`，
地址沿用 `D_IDENTITY_BASE_URL`。缺配置/依赖拒绝时保持待发，业务正常保存；
集中审计202表示可靠接收，不表示查询已可见。仅保留主体引用、状态/评分等
必要变更，原eventId/requestId固定，不外发完整描述、说明、联系方式或图片。

`POST /outbox/{id}:retry` 和 `POST /audit-outbox/{id}:retry` 需当前管理权限、
5–500字原因和幂等键，只恢复原DEAD记录。修复服务身份/依赖后在管理页填原因，
后台重放原payload/key；确认下架及恢复顺序后再核查工单。缺原快照的历史记录
不能通过此接口重建请求；已确认RELEASE后拒绝BLOCK恢复。管理回执/原因/审计同事务，
预算重置但认领代数不回退。`GET /audit-outbox` 展示待发集中审计。

管理页已接原 `/admin/ticket`，覆盖维护、明确候选和DEAD处置使用现有会话。
新Vue行为suite位于 `web/src/admin/ticket/closeout.test.mjs`，主代理需接入Make/CI；
本轮使用仓库外Make操作层验证，未修改共享入口或Compose。

2026-11-25 集成候选已实现 12 个契约操作。JWT 本地验签后使用原令牌在线查询
TICKET_REPORT/READ/DISPATCH/REPAIR/MANAGE，读操作仍按工单关系裁剪，身份依赖
故障返回 503，不放行写入。Compose 须注入 D_IDENTITY_BASE_URL。

工单迁移、流转日志、原始 M1 写回及通知同事务保存，HTTP 在提交后执行。
BLOCK 尚未 SENT 时 RELEASE 等待，迟到 worker 不能覆盖新认领的确认/死信。
同键并发在取得工单锁后再次回读回执。首次失败和进程中断由 outbox 恢复。

M1已提交但响应断连、响应体无法解析时，同样进入待补偿；完整
RestClientException由写回客户端处理，不能在本地状态提交后泄漏500。
重试最多两次，均复用同键和原始载荷；首次失败不消耗后台重试预算。
独立HTTP/PG回归包含响应断连、非法JSON，先实际202断言红灯再修复。
本地PENDING在后台重放确认后变为SENT，状态日志仍只有一次迁移。

实际test已在M1提交后分别丢弃三次BLOCK和三次RELEASE响应；
首次返回202，后台同键同载荷确认后待补偿归零，每座位仅保留下架/释放两条历史。
当前运行版本为 `fbbf309`；M3全量139项HTTP/PG回归通过。

学生 `/student/repair` 已增加相关工单工作区，支持按工单关系和当前权限
开工、完工、验收、退回、取消和评价。管理页分别按TICKET_DISPATCH和
TICKET_MANAGE控制派单与待补偿；10项Vue行为、类型及构建通过，
运行 `make test-web-ticket`。新工作区源码已提交，尚未部署到test或完成浏览器验收。

服务凭据使用 `make identity-service-issue/renew` 发行和更新，配置 M3_SERVICE_TOKEN、
D_NOTIFY_M3_TOKEN 和 M1_M3_SERVICE_SUBJECT。缺凭据保留 PENDING/DEAD，不假装写回成功。
派单/改派给本次维修人员发送 TICKET_ASSIGNED，验收通过/退回给上报人发送
TICKET_ACCEPTANCE_RESULT；按持久流转 ID 区分事件，并保留旧派单/评价模板兼容。
真实 LOG 消息入库与面向用户的渠道送达是不同验收项。

此前集成已由 PR75 合入主线。本机 test 两条链路用例见 `tests/e2e/README.md`；
生产镜像发布与正式回滚未由本地测试替代。

### 定时升级事务修复（2026-11-25）

此前集成候选已由 PR75 合入 main；本轮修复保留于独立
`feature/REQ-X-010-notify-workflow-hardening`，未更新运行环境。
`poll()` 通过 Spring 定时代理建立事务，使升级认领标记、两阶段时间线及通知入队
同一批次提交；同类调用 `escalateDue()` 不再依赖被绕过的事务注解。
真实 PG 注入第二阶段通知约束失败后整批回滚，恢复轮询只升级一次；
并发轮询及 Spring 注册 Runnable 均有回归，现共六项升级测试。

三套 Compose 透传 `M3_SUPERVISOR_USER_ID`、
`M3_ESCALATION_DISPATCH_TIMEOUT`（默认 30m）及
`M3_ESCALATION_REPAIR_TIMEOUT`（默认 4h）。上级须配置实际账号，默认 0 留可见 DEAD，
不能靠重试自动修复；本轮未设置运行环境上级账号或验收真实通知送达。

### 在线升级阈值（REQ-D-005）

每轮升级扫描通过已有 `D_IDENTITY_BASE_URL` 和 `M3_IDENTITY_SERVICE_TOKEN`
读取两个既有分钟键（m3、dispatch或repair、timeout-minutes三段以点分隔）。
服务令牌经现有本地 JWT decoder 验签，并通过现有 authorize 自查当前
AUDIT_SUBMIT；身份服务负责账号、服务绑定和权限，不使用 JWT 旧权限数组放行。
缺凭据、错服务、当前资格被拒绝时不读取配置。

线上值为正 int32 JSON 整数分钟，响应必须匹配实际 key、正版本、ETag 和元数据。
每键使用更高版本；同版本异值或版本回退不能覆盖有效快照。
身份种子120/480分钟在可用时直接生效；部署30m/4h只作为首次没有有效值时的降级值，
不改种子、不覆盖已配置值。取得线上值后故障使用该进程最后有效值；
进程重启后的首次故障仍使用部署值，last-good未持久化，不声称跨重启保存。
正常恢复后下一轮刷新，默认扫描周期60秒。两键独立降级，不重置既有升级标记。

配置 HTTP 连接1s/读取3s，网络/5xx最多两次重试，在工单数据库事务外执行。
一轮取得不可变快照后，两阶段认领、时间线、通知及集中审计待发仍同一短事务；
实际定时 Runnable、并发及第二阶段失败回滚均由 HTTP/PG 回归验证。
`/actuator/info` 新增 `m3EscalationConfig`，每阶段含 seconds、version、
source（IDENTITY/LAST_GOOD/DEPLOYMENT）、degraded；无凭据或个人数据。
无需新增环境变量、迁移或部署接线，现有 M3 身份服务凭据需保留当前 AUDIT_SUBMIT。
候选、模块测试和云验收分别见 [交付记录](../../docs/60-M3在线升级阈值任务与交付.md)。

## 本地运行

```bash
# 方式一：容器（含 PostgreSQL）
make up-min SVC=m3-ticket

# 方式二：宿主机（支持 IDE 断点调试）
make up-min SVC=postgres
make run-svc SVC=m3-ticket

# 健康检查 / 接口文档
curl http://localhost:18083/actuator/health
open http://localhost:18083/swagger-ui.html
```

## 提交顺序（AGENTS.md R-42 / docs/10）

每个功能都按 **四段式** 拆分，禁止把契约 / 测试 / 实现 / 文档塞进一个提交：

```
contract(m3-ticket)  →  test(m3-ticket)  →  feat(m3-ticket)  →  docs(...)
     改契约              失败测试(红)          实现(绿)         状态记录
```

**测试提交必须早于实现提交**——这是"测试先行"唯一的可验证证据。
`test` 提交的 diff 中若出现 `src/main/`，CI 会以 `C-09` 拦截（防"先写完再事后拆分"）。

## 本服务在关键路径上的位置

见 [`docs/10-实施序列与提交剧本.md`](../../docs/10-实施序列与提交剧本.md) §3。

> 依赖 M1 的 `room-blocks` 接口（`G1-25`/`G1-26`）。


## 分层约定（AGENTS.md §6）

```
com.fudan.csp.m3ticket
├── api/               Controller 与 DTO（不得写业务逻辑）
├── application/       Service / 用例编排
├── domain/            领域模型与业务规则（可测性最高，变异测试目标）
└── infrastructure/    持久化、外部调用（Repository、HTTP 客户端）
```

- 对外 DTO 与数据库 Entity **必须分开**，禁止把 Entity 直接序列化为响应。
- Controller 里禁止写业务逻辑；Repository 里禁止写业务规则。
- 时间相关逻辑必须注入 `Clock`，不得直接 `LocalDateTime.now()`（R-21）。
