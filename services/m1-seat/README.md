# m1-seat —— M1 自习座位预约

2026-11-27截止一致性：签到、超时与宽限提醒共同使用创建回执的checkinDeadline，
取与timeTo的较早值；改配置只影响新预约。遗留无快照时使用在线窗口配置，
依赖不可用保留等待；无效快照不能扩大窗口，也不能占满正常到期扫描配额。
新BEFORE/GRACE提醒使用保存的北京时间绝对截止，不把提醒间隔写成宽限。
查询和页面突出真实截止与签到状态；GAP-006维修影响既有预约仍待决。

2026-11-25 收尾候选增加 `POST /api/m1/v1/room-blocks:claim`：
仅 M2 的有限时段申请，使用原 `M2_APPROVAL:{sourceRef}:block` 键。
在所有预约写入共用的房间锁内调用统一可用性判定后占用，
成功与来源日志、审计待发原子提交。冲突 409 的首次结果也持久化，
资源后来变化不会使响应丢失后的同键重试反转。
原维护 `block` 仍保留已有个人预约，未修改 M3 下架语义。
五项真实 PostgreSQL/HTTP 测试先失败、实现后通过；含与个人预约同时写入的单赢家。
既有下架释放合计 27 项回归通过。新协议仍需 M2 消费和整栈部署验收，
不能用接收端测试代替全业务通过。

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
可选历史来源校验本人、原座位和时长。G1-24 另提供历史查询与再次预约入口。

并发协议：创建先锁用户请求键，再取 `pg_advisory_xact_lock(7102,hashtext(roomId字符串))`。
事务使用READ_COMMITTED，等锁后重读已提交状态；锁等待上限5秒。
后续G1-25/26阻断写操作必须使用相同房间锁后读写状态，才能保证与创建原子互斥。
17个创建集成/边界测试使用真实PostgreSQL和HTTP夹具，包括并发、停用优先级与V2迁移重复执行；不是六服务已部署联调。

后续块已接通 D-identity 配置/JWKS、预约提醒（G1-22）和违约封禁（G1-23）。
真实环境联调、前端和其余接口仍按剧本推进。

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

`GET /api/m1/v1/room-blocks?roomId=<id>&status=ACTIVE&page=0&size=20` 查询当前保存的教室阻断记录。
持有 `SEAT_STATE_HISTORY_READ` 的管理或验收账号可查询任意教室；已绑定的 M2/M3 JWT 必须携带匹配的
`X-Caller-Service`，并且只返回各自来源的记录和计数。记录按创建时间、阻断 ID 倒序。
可选状态为 `ACTIVE`（尚未释放）和 `RELEASED`，缺省返回两种状态。限时记录是否影响预约仍由起止时间决定。
列表仅读取 M1 数据库，分页数据和总数来自同一快照，D-space 不可用时仍可查询已保存的记录。

审计HTTP在业务提交后执行，1秒连接/3秒读取、最多重试2次；失败保留PENDING，恢复后以原eventId去重重试。
队列通过SKIP LOCKED支持多实例，不持业务房间锁；未配置审计凭证时事件保持待发，不能视为已审计。
非UUID追踪头保留在审计after.traceId，requestId使用它确定性映射的UUID；合法UUID原样保留。
V3迁移不改旧脚本；全局来源唯一约束若发现历史重复，会显式失败，禁止自动丢弃或合并历史。

M2/M3调用方、服务账号发行及审计授权仍需对应owner对接；测试用真实PostgreSQL和HTTP夹具，不代表整条审批/报修链路已联调验收。

## 已交付：G1-27/28 状态追溯与整教室预校验

`GET /api/m1/v1/seat-states/{seatId}/history`：可选带时区的`from/to`须成对，按日志发生时间左闭右开过滤；
未指定时返回全部现有日志，按`occurredAt,id`升序。只读本库原始日志，保留三种来源及原业务单号，
旧日志的`fromStatus/sourceRef/reason/operator`缺失时显式返回null；不查询账号个人资料，不伪造历史。
D-space提供座位编号和房间ID，停用但未注销的座位仍可查；无日志返回空数组，注销404、依赖故障503。

JWT的`permissions`数组必须含`SEAT_STATE_HISTORY_READ`，按用户确认允许管理/验收账号查询全部院系。
角色名、学生`SEAT_BOOK`、调用头均不授予此权限；D-identity管理员需要分配权限后才能进行真实联调（GAP-036）。

`GET /api/m1/v1/availability-check?roomId=<id>&from=<带时区时间>&to=<带时区时间>`：
复用`M1_M2_SERVICE_SUBJECT`与`X-Caller-Service=m2-room`的现有服务身份绑定；普通学生、错服务或缺配置均403。
它查询D-space主数据与开放窗口、本库活动阻断和有效预约，并复用唯一AvailabilityCalculator。
200中的`bookable=false`为正常冲突；按主数据、开放窗口、阻断、预约顺序列出全部冲突，阻断保留source/sourceRef。
没有在用座位的房间也不可预约；`totalSeats`只计在用座位，`occupiedSeats`计不同有效重叠预约座位，
即使座位后来停用/注销也保留冲突，因此两者没有大小约束。预约编号样本按seatId升序最多5个，
不暴露用户/预约详情，不伪造已注销座位编号。时段可非整点或跨日，不施加个人预约的时长限制。

阻断和预约在同一本库只读REPEATABLE_READ快照读取；检查不锁资源、不写日志，不保证后续写入必成功。
请求含纳秒时间时仍保持精确半开语义：SQL显式选择微秒边界，候选占用由唯一判定器按原Instant过滤，避免驱动舍入漏冲突。
依赖故障返回503；已有超时和最多2次幂等重试不变。后续业务写入仍需按已有协议重检、获取房间锁。
没有新依赖、配置或迁移；通过`make test`/`make verify`验证，六服务部署联调与M2调用方G2-22仍待对应owner配合。

## 已交付：G1-20/21 签到与超时违约

`GET /api/m1/v1/rooms/{roomId}/checkin-code`只接受绑定教室的独立设备Bearer凭证，学生JWT无法取码；
返回12位随机十六进制日码，`Cache-Control: no-store`。按Asia/Shanghai日期持久化，多实例共享且并发不重复生成；
次日零点旧码失效，新码按需生成，无需依靠零点调度。详见ADR-0004；日码无法证明本人在场。

`POST /api/m1/v1/checkins`接收`reservationId/code`及必填`Idempotency-Key`，JWT须有SEAT_BOOK且为本人预约。
窗口为`[timeFrom,min(timeFrom+当前在线宽限,timeTo))`；默认宽限来自D-identity的`m1.checkin.window-minutes=15`，
读取失败返回503。同键同体返回原始收据，同键异体409；新键重复有效签到返回首次时间且alreadyApplied=true，不重复日志。
首次时间统一PostgreSQL微秒精度，窗口判断仍使用完整Clock时间；其他用户预约404，错教室/过期日码均明确409。

后台默认每30秒补处理，每轮最多100笔已到期RESERVED预约；与创建/释放共享房间锁，与签到共享预约行锁。
到期原子写入VIOLATED、每预约唯一seat_violation、M1_SELF释放日志和通知outbox；有效占用查询自然不再计入该预约。
释放日志表示M1预约占用结束，其他来源阻断仍由唯一判定器约束；不删除其他来源记录，也不保证座位已通过全部可预约规则。
签到窗口配置读取失败则暂缓超时修改，恢复后补处理；重启/多实例重复轮询不重复违约。

通知使用SEAT_VIOLATED模板和AUTO渠道，bizKey固定`m1:reservation:<id>:violated`，与Idempotency-Key一致。
优先采用创建收据中的教室名/座位号；遗留预约经D-space HTTP补元数据，失败保持待发，业务释放不回滚。
载荷先单独持久化再HTTP发送，防止接受后崩溃导致重试正文变化；1秒连接/3秒读取，幂等HTTP最多重试2次，失败30秒后重试。
outbox的SENT表示D-notify已202受理，最终渠道投递由D-notify负责；缺凭证绝不伪造身份或标记成功。

| 环境变量 | 含义 |
|---|---|
| M1_CHECKIN_DEVICE_HASHES | JSON对象：教室ID→设备令牌SHA-256摘要；默认空集合。管理员在仓库外生成至少32随机字节令牌，安全分发到屏幕；替换配置并重启撤销 |
| M1_CHECKIN_CONFIG_TOKEN | 专用服务身份，允许读取签到窗口；遗留通知另需D-space主数据读取。为空时不运行超时修改 |
| D_NOTIFY_M1_TOKEN | D-notify发送服务凭证；为空时通知保留PENDING |
| M1_CHECKIN_SCHEDULING_ENABLED | 默认true；测试可false，仅禁后台调度 |
| M1_CHECKIN_POLL_MS | 默认30000，必须为正 |

Compose已透传上述变量，实际值仅放入被忽略的环境文件；使用`make up-min SVC=m1-seat,d-space,d-identity,d-notify`启动开发环境。
V4/V5为独立幂等迁移，不改旧迁移；通过真实PostgreSQL、JWKS、HTTP夹具及实际调度测试。真实凭证发行、部署通知链路和学生页面仍待GAP-038/G1-30。

## 已交付：G1-22 预约提醒与本人取消

新预约在事务外读取在线`m1.remind.before-minutes/grace-minutes`（默认15/10），锁内原子保存预约、来源日志、创建收据和两条提醒。
参数变更用于新预约；相同请求重放不重排。V7新增`seat_reminder`与`reservation_cancel_receipt`，保留V6排他约束，不改旧迁移。

开始前提醒提前向D-notify提交带scheduledAt的SEAT_REMIND_BEFORE；宽限到期后在预约行锁内重检仍为RESERVED、未超过当前签到期限与预约结束，再提交SEAT_REMIND_GRACE。
稳定bizKey为`m1:reservation:<id>:remind-before|grace`，和Idempotency-Key一致；只用D-notify HTTP，不连接其数据库。
载荷及发送意图在POST前持久化；新受理202、同键重放200都有效，响应校验消息ID、bizKey及状态，错误响应不算成功。
1秒连接、3秒读取、最多重试2次；失败30秒后重试。过期、签到、取消或违约的提醒不再创建；旧预约不无依据追补新提醒。

`POST /api/m1/v1/reservations/{id}:cancel`需本人JWT、SEAT_BOOK及请求键；其他用户404，终态409。
RESERVED/CHECKED_IN可取消，释放及M1_SELF日志、提醒抑制同事务；同键精确重放，新键重复取消无第二次日志。
优先复用创建/取消快照；遗留元数据确需D-space时在锁外获取，失败503且不写业务。取消不等待D-notify可用。

已受理的定时提醒后台DELETE。发送结果不确定时按bizKey查询恢复messageId，失效业务只查询/撤销而不POST；未查到继续CANCEL_PENDING待对账，可能需管理员配合确认。
远端SENT不能撤回，本地记COMPLETED；远端FAILED按现有契约不可取消则保留CANCEL_PENDING，不能伪报撤销成功（GAP-039）。
ACCEPTED只表示D-notify已受理，最终渠道投递由D-notify负责；跨服务实际发送与撤销存在竞态边界，需真实部署验收。

后台独立受`M1_REMINDER_SCHEDULING_ENABLED=true`、`M1_REMINDER_POLL_MS=30000`控制；Compose已透传。
复用`D_NOTIFY_M1_TOKEN`和`M1_CHECKIN_CONFIG_TOKEN`，前者需通知创建/查询/撤销权限，后者读取当前签到窗口；缺凭证或配置故障保持待处理，不使用陈旧窗口。
每轮两遍、每遍最多50个候选，先持久化意图再重检发送；多实例通过统一预约→提醒行锁顺序防重复；不持教室锁做通知HTTP。
19项真实PG/HTTP及实际调度测试覆盖时效、幂等、丢响应、并发、故障补偿、取消权限和两项遗留取消回归；完整验证245项Java测试通过。

## 已交付：G1-23 违约查询与预约封禁

`GET /api/m1/v1/violations` 使用签名权限：`SEAT_BOOK` 只查本人，`SEAT_VIOLATION_READ_ALL` 可查全校或指定用户。分页按发生时间、违约 ID 倒序。优先使用预约快照，遗留记录缺快照时读取 D-space；无法取得真实名称则返回 503。

新预约使用 D-identity 的 `m1.violation.limit`（默认3）及 `m1.violation.ban-days`（默认7）。封禁只拦截新预约，403 包含 `details.suspendedUntil`；现有预约和成功的幂等重放仍可用。封禁期间的违约保留，解禁后重新累计。配置读取失败时新预约返回 503，违约查询和超时任务不依赖封禁配置。

部署时先更新 D-identity，使 Flyway 新种子建立配置与专用权限，再更新 M1。管理账号刷新登录令牌后才能获得新权限；部署环境需验收真实角色、配置和联调流程。

## 已交付：G1-24 预约历史与复用

`GET /api/m1/v1/reservations` 分页读取本人记录，支持成对的 `from`/`to` 半开区间筛选。`GET /api/m1/v1/reservations/{id}` 读取本人详情，未知或他人的预约均返回 404。状态和签到时间取当前记录，展示字段和创建时的签到截止优先取预约快照。无快照的遗留记录才查询 D-space 和签到配置，依赖不可用时返回 503。

`POST /api/m1/v1/reservations:reuse` 接受本人原预约 ID、新开始时间和 `Idempotency-Key`。服务端从原记录读取座位和时长，新预约沿用创建入口的封禁、时段、阻断、冲突和提醒规则。相同请求键重放成功响应时只保留一笔预约及一组提醒。

## 已交付：G1-29 运营统计

`GET /api/m1/v1/statistics/rooms?from=2026-10-23&to=2026-10-24` 需 `STATISTICS_READ`。指定 `roomId` 可查看单个教室。日期按上海时区左闭右开，响应仅含教室级利用率、周转率、违约数与按小时的预约座位小时。

查询使用 D-space 当前的教室、座位启用状态和开放规则。它反映当前规则下对历史预约的计算结果。D-space 不可用时统计返回 503，其他预约操作走各自的依赖与降级路径。

## D-01 资源预约日程

`GET /api/m1/v1/operations/reservations?from=2026-11-26&to=2026-11-27&page=0&size=20`
每次通过 `D_IDENTITY_BASE_URL` 的 `/authorize` 查询 JWT 本人的当前
`STATISTICS_READ`，授权范围沿用全校运营统计；旧 JWT 权限声明不作为放行依据。
当前无权限403、身份失效401、依赖无法确认503。普通账号本人权限查询不需要新服务token。
请求头中的调用方名称不能授予权限。

必填上海日期区间为 `[from,to)`，最大31天，返回与区间重叠的完整预约。
可选正整数 `roomId`、`seatId` 及 `status`；默认包括
`RESERVED/CHECKED_IN/COMPLETED/VIOLATED/CANCELLED`。
分页默认0/20、size最大100；按开始时间、预约ID升序，
总数和当页来自同一本库只读快照，跨页请求不保证冻结。
只接受列出的查询参数，重复或未知参数400；参数转换/筛选错误可先于在线权限返回400，
匿名或无效JWT仍由Spring认证拒绝。合法查询必须通过在线权限后才能读取记录。

记录仅含 `reservationId/roomId/seatId/timeFrom/timeTo/status`，不输出人员字段。
只查 M1 本库，不取 D-space 名称或快照，已注销资源的原ID仍保留可查；
无匹配200空页。原本人列表与详情继续限制本人。
此页面不包含 M2整教室占用、维修阻断和开放时间，也不表示实时可用性。

管理页面为 `/admin/operations/reservations`，导航和守卫均使用当前用户的
`STATISTICS_READ`。表单支持资源、状态、日期和分页，撤权或账号变化清除结果，
拒收旧请求迟到响应。只展示资源信息，无用户搜索和个人详情跳转。

通过 `make test-web-seat-operations` 执行新日程3项及原运营4项真实Vue行为，
现有CI已调用该目标；`make test-web-navigation-closeout` 验证真实导航与权限。
`make -f Makefile -f scripts/resource-reservations-tools.mk check-resource-reservations`
执行7项PG/HTTP和Vue/导航；`RESOURCE_SCHEDULE_MVN`可显式设置Maven临时目录参数。
前端类型和构建使用
`make -f Makefile -f web/src/admin/operations/reservations-tools.mk build-web-resource-reservations`，
不安装或清空共享依赖。无需新环境变量、依赖或迁移；运行时验收须在后续固定版本进行。
