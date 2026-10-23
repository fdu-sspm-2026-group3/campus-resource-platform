# m1-seat —— M1 自习座位预约

| 项 | 内容 |
|---|---|
| Owner | **G1 / P1** |
| 契约 | [`contracts/m1-seat.v1.yaml`](../../contracts/m1-seat.v1.yaml)（**唯一真源**，AGENTS.md R-08） |
| 基础路径 | `/api/m1/v1` |
| 数据库 | `db_m1_<env>`（**只能访问本库**，AGENTS.md R-05） |
| 端口（宿主机） | dev `18081` ｜ test `28081` ｜ prod `38081` |
| 容器内端口 | `8080` |
| 迁移脚本 | [`src/main/resources/db/migration/`](src/main/resources/db/migration/) |

## 本服务负责的接口

座位搜索 / 预约 / 签到 / 违约 / 统计 / room-blocks

## 本地运行

```bash
# 方式一：容器（含 PostgreSQL）
make up-min SVC=m1-seat

# 方式二：宿主机（支持 IDE 断点调试）
make up-min SVC=postgres
make run-svc SVC=m1-seat

# 健康检查 / 接口文档
curl http://localhost:18081/actuator/health
open http://localhost:18081/swagger-ui.html
```

## 提交顺序（AGENTS.md R-42 / docs/10）

每个功能都按 **四段式** 拆分，禁止把契约 / 测试 / 实现 / 文档塞进一个提交：

```
contract(m1-seat)  →  test(m1-seat)  →  feat(m1-seat)  →  docs(...)
     改契约              失败测试(红)          实现(绿)         状态记录
```

**测试提交必须早于实现提交**——这是"测试先行"唯一的可验证证据。
`test` 提交的 diff 中若出现 `src/main/`，CI 会以 `C-09` 拦截（防"先写完再事后拆分"）。

## 本服务在关键路径上的位置

见 [`docs/10-实施序列与提交剧本.md`](../../docs/10-实施序列与提交剧本.md) §3。

> ★ **`G1-25` / `G1-26`（`room-blocks:block` 与 `:release`）是全项目交汇点**：
> 这两块完成前，M2 与 M3 的写回链路都无法开工。


## 分层约定（AGENTS.md §6）

```
com.fudan.csp.m1seat
├── api/               Controller 与 DTO（不得写业务逻辑）
├── application/       Service / 用例编排
├── domain/            领域模型与业务规则（可测性最高，变异测试目标）
└── infrastructure/    持久化、外部调用（Repository、HTTP 客户端）
```

- 对外 DTO 与数据库 Entity **必须分开**，禁止把 Entity 直接序列化为响应。
- Controller 里禁止写业务逻辑；Repository 里禁止写业务规则。
- 时间相关逻辑必须注入 `Clock`，不得直接 `LocalDateTime.now()`（R-21）。

## 已交付：G1-14/15 搜索

`GET /api/m1/v1/rooms/{roomId}/available-seats?from=<带时区时间>&to=<带时区时间>`，
可选 `powerSocketType=FIXED|RAIL|NONE`、`floor`、`minCapacity`；返回按 seatId 升序的数组。
要求有效 JWT；院系只从已验证的 `departmentId` 声明取得，不能由查询参数指定。
校级 `visibility=CAMPUS` 或本人院系房间可查；其他院系返回403。

`D_SPACE_BASE_URL`（含 `/api/d/space/v1`）和 `D_IDENTITY_JWKS_URI` 通过环境变量配置。
主数据/开放时间经 D-space HTTP 获取，预约及阻断仅查询 M1 本库，最后统一复用 AvailabilityCalculator。
公钥本地缓存10分钟；依赖连接超时1秒、读超时3秒，幂等读取最多重试2次。
依赖异常或主数据不完整返回503，不把故障当作座位可用。旧房间 floor 未补齐时按 GAP-034 处理。
未引入模拟业务数据或跨库读取；搜索块之外的功能按后续阶段单独交付。

## 已交付：G1-16/17 预约创建与时间限制

`POST /api/m1/v1/reservations`：有效 JWT 必须含 `SEAT_BOOK`；用户及院系取认证声明。
请求必须带 `Idempotency-Key`（非空、至多128字符）及 `seatId/timeFrom/timeTo`。
时间按 Asia/Shanghai 判断：整点开始、秒及小数秒为零、正整数小时，区间落在当日开放时段内；结束可恰好为次日零点。
`D_IDENTITY_BASE_URL`（含 `/api/d/identity/v1`）配置读取地址，每次新建读取
`m1.booking.max-hours` 与 `m1.checkin.window-minutes`，不缓存、不重新部署即可生效。
约定默认值4小时/15分钟由配置中心提供；缺失或非法值、超时、依赖故障返回503，绝不私自放宽限制。

座位详情、教室和开放窗口通过 D-space HTTP 获取，复用 AvailabilityCalculator；
重叠预约返回409 `SEAT_ALREADY_TAKEN`，阻断返回409并携带 `blockSource/sourceRef`。
预约、`M1_SELF` 来源日志和成功响应快照在同一本库事务提交；
同用户同键重试返回首次201快照，不重复写入，也不依赖当时的上游状态；不同内容返回409。
可选历史来源仅校验本人、原座位和时长，独立历史查询/再次预约操作仍待G1-24。

并发协议：创建先锁用户请求键，再取 `pg_advisory_xact_lock(7102,hashtext(roomId字符串))`。
事务使用READ_COMMITTED，等锁后重读已提交状态；锁等待上限5秒。
后续G1-25/26阻断写操作必须使用相同房间锁后读写状态，才能保证与创建原子互斥。
17个创建集成/边界测试使用真实PostgreSQL和HTTP夹具，包括并发、停用优先级与V2迁移重复执行；不是六服务已部署联调。

阶段限制：D-identity实际配置/JWKS接口仍为GAP-032；本块完成M1消费方。
提醒安排待G1-22，违约封禁校验待G1-23及ADR-0005；因此完整POST契约仍登记GAP-035/PENDING，
不可把本块当作所有预约生命周期功能或生产验收已完成。签到、自动违约、前端和其他接口继续按剧本推进。
