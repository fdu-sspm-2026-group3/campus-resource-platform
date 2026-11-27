# m2-room —— M2 整教室预约与审批

2026-11-27产品体验增量：v2预检复用真实空间、在线时长、审批规则与M1可用性，
与正式提交相同接受整点时段；`pendingForMe=true`先按当前待处理节点过滤再分页。
`GET /api/m2/v2/room-bookings/{id}/participants`先执行详情的当前权限/关系检查，
以可信服务身份解析申请人及当前两条链的相关姓名。身份姓名故障独立降级为
namesAvailable=false，不扩大人员目录、不返回联系方式，不代表历史姓名或资格。
页面使用申请预检、姓名节点、规则表单和正确202消费，部署状态见docs82。

| 项 | 内容 |
|---|---|
| Owner | **G2 / P3** |
| 契约 | [`contracts/m2-room.v1.yaml`](../../contracts/m2-room.v1.yaml)（**唯一真源**，AGENTS.md R-08） |
| 基础路径 | `/api/m2/v1` |
| 数据库 | `db_m2_<env>`（**只能访问本库**，AGENTS.md R-05） |
| 端口（宿主机） | dev `18082` ｜ test `28082` ｜ prod `38082` |
| 容器内端口 | `8080` |
| 迁移脚本 | [`src/main/resources/db/migration/`](src/main/resources/db/migration/) |

## 本服务负责的接口

申请 / 单级审批 / 查询 / 时间线

2026-11-25 本地候选已实现 `POST /room-bookings`：当前在线权限、整点和按教室时长、
D-space 教室查询、M1 冲突预校验；单级流程指定审批人的版本快照。
申请、节点、SUBMITTED 记录及首次 201 回执在同一 PostgreSQL 事务中提交。
回放仍校验当前权限，返回首次结果；不重读新的时长或更换审批人。
不返回明文联系方式。提交只受理审批，不占用教室。

必要配置为 `D_IDENTITY_BASE_URL`、`D_IDENTITY_JWKS_URI`、`D_SPACE_BASE_URL`、
`M1_BASE_URL`、`M2_SERVICE_TOKEN`。M1 使用专用 M2 服务令牌，不能用申请人令牌替代。
每间教室须有 D-identity 的 `m2.room.<roomId>.max-booking-minutes` 配置和 M2 单级流程绑定。
配置缺失/非法或必要依赖不可用返回 503，不用 60 分钟兜底受理；健康检查仍可用。

新增 12 项真实 PostgreSQL/HTTP 回归先全红，再与原 5 项权限回归一起通过。
列表、详情、approve/reject/cancel、timeline 均已实现；审批人通过
`PUT /approval-flows/{roomId}` 受控配置，检查配置人当前 IDENTITY_MANAGE、
真实教室及目标当前 ROOM_BOOKING_APPROVE，更新流程不替换在途审批人。
审批、操作回执和 M1 原始 BLOCK 同事务提交，外发失败返回 202 并后台恢复，
详情 syncStatus 反映实际同步结果。驳回至少五字；待审批撤销不产生无效释放。
已通过申请不能直接驳回或撤销，该扩展流程尚未冻结。

本机 test 已通过真实申请、审批占用、驳回、撤销、其他时段不受影响和来源叠加验证。
test 时长初始化为显式 opt-in 的新 repeatable；需先确认真实教室 ID，
不改旧种子，不覆盖管理员配置。当前模块32项测试通过；
多级匹配、按级超时、已通过撤销审批、集中审计和通知仍待交付。

审批通过前会以M2服务身份重新查询申请原时段的M1可用性；冲突409、
预校验故障503均保持待审批且无新的审批副作用。HTTP在本地事务外，
提交时持锁重新检查资格、状态和首次回执；成功回放不重新查询M1。
预校验不是资源锁，检查与阻断之间的跨服务竞争仍待U-08确认。
实际test已复现申请后新增M1预约导致409、取消该测试预约后同键审批成功。

学生 `/student/room-booking` 和管理 `/admin/room` 已提供申请、分页、详情时间线、
待审批撤销、指定审批人通过/驳回；202提示已保存待同步。11项Vue行为和
类型/构建通过，运行test已更新；浏览器host不可用，375px实测尚未执行。
运行 `make test-web-room-booking`；真实接口链路运行 `make e2e-business`，
凭据通过仓库外 `E2E_ACTORS_FILE` 传入，不在文档或版本库保存秘密。

## 本地运行

```bash
# 方式一：容器（含 PostgreSQL）
make up-min SVC=m2-room

# 方式二：宿主机（支持 IDE 断点调试）
make up-min SVC=postgres
make run-svc SVC=m2-room

# 健康检查 / 接口文档
curl http://localhost:18082/actuator/health
open http://localhost:18082/swagger-ui.html
```

## 提交顺序（AGENTS.md R-42 / docs/10）

每个功能都按 **四段式** 拆分，禁止把契约 / 测试 / 实现 / 文档塞进一个提交：

```
contract(m2-room)  →  test(m2-room)  →  feat(m2-room)  →  docs(...)
     改契约              失败测试(红)          实现(绿)         状态记录
```

**测试提交必须早于实现提交**——这是"测试先行"唯一的可验证证据。
`test` 提交的 diff 中若出现 `src/main/`，CI 会以 `C-09` 拦截（防"先写完再事后拆分"）。

## 本服务在关键路径上的位置

见 [`docs/10-实施序列与提交剧本.md`](../../docs/10-实施序列与提交剧本.md) §3。

> 依赖 M1 的 `room-blocks` 接口（`G1-25`/`G1-26`）与 `availability-check`（`G1-28`）。


## 分层约定（AGENTS.md §6）

```
com.fudan.csp.m2room
├── api/               Controller 与 DTO（不得写业务逻辑）
├── application/       Service / 用例编排
├── domain/            领域模型与业务规则（可测性最高，变异测试目标）
└── infrastructure/    持久化、外部调用（Repository、HTTP 客户端）
```

- 对外 DTO 与数据库 Entity **必须分开**，禁止把 Entity 直接序列化为响应。
- Controller 里禁止写业务逻辑；Repository 里禁止写业务规则。
- 时间相关逻辑必须注入 `Clock`，不得直接 `LocalDateTime.now()`（R-21）。
