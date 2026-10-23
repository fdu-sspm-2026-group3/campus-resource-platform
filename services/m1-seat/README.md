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

## 已交付：G1-25/26 教室阻断与按来源释放

`POST /api/m1/v1/room-blocks:block`、`POST /api/m1/v1/room-blocks:release`。
请求字段及幂等键格式见 `contracts/m1-seat.v1.yaml`；只允许已验签的专用服务身份调用：

| 环境变量 | 用途 |
|---|---|
| `M1_M2_SERVICE_SUBJECT` | M2专用服务账号的JWT sub；只接受m2-room / M2_APPROVAL |
| `M1_M3_SERVICE_SUBJECT` | M3专用服务账号的JWT sub；只接受m3-ticket / M3_MAINTENANCE |
| `D_IDENTITY_AUDIT_TOKEN` | M1上报审计的服务凭证；只在内存使用，不写数据库 |
| `M1_AUDIT_POLL_MS` / `M1_AUDIT_RETRY_SECONDS` | 审计队列轮询毫秒/失败重试秒，默认30000/30 |
| `M1_AUDIT_SCHEDULING_ENABLED` | 默认true；测试夹具可独立控制调度 |

未配置对应账号或两个服务共用账号时拒绝；仅伪造X-Caller-Service、普通学生、来源或调用头不匹配均无权写入。
block从D-space读取教室及当前在用座位，写整室阻断与逐座位来源日志；不取消或改动已有预约。
source/sourceRef唯一定位一个生命周期，不可改绑房间；释放后新业务必须使用新业务单号。

release按用户确认的方式重新读取当前在用座位；读取失败返回503且保留原阻断。
有限时段按原左闭右开区间判断剩余占用；无限期按释放时刻判断（PostgreSQL微秒精度）。
`stillBlockedSeats`按seatId升序，仍有其他来源阻断、RESERVED或CHECKED_IN预约的座位不会计入恢复数；
`restoredSeatCount`只表示无剩余占用，不承诺已通过开放时间和主数据等全部可预约校验。
剩余占用复用AvailabilityCalculator的同一规则；来源日志会保留其他阻断或CHECKED_IN/RESERVED状态。

同一来源先取生命周期事务锁，再取与预约创建相同的房间锁7102；READ_COMMITTED等锁后读最新已提交状态。
状态、日志、响应快照和审计待发项原子提交。同键同体仅alreadyApplied变true，不重新读外部数据或重复写入；同键异体409。
迟到的block重试返回首次动作快照，即使其中status仍为ACTIVE，也不会重新激活已释放的记录；它不是当前状态查询。

审计HTTP在业务提交后执行，1秒连接/3秒读取、最多重试2次；失败保留PENDING，恢复后以原eventId去重重试。
队列通过SKIP LOCKED支持多实例，不持业务房间锁；未配置审计凭证时事件保持待发，不能视为已审计。
非UUID追踪头保留在审计after.traceId，requestId使用它确定性映射的UUID；合法UUID原样保留。
V3迁移不改旧脚本；全局来源唯一约束若发现历史重复，会显式失败，禁止自动丢弃或合并历史。

M2/M3调用方、服务账号发行及审计授权仍需对应owner对接；测试用真实PostgreSQL和HTTP夹具，不代表整条审批/报修链路已联调验收。
