# m2-room —— M2 整教室预约与审批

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

当前已实现 `POST /api/m2/v1/room-bookings`：在线权限校验、教室与时长读取、
M1 冲突预校验、单级流程快照及事务幂等入库。成功返回 `201 PENDING_L1`。
申请列表、详情、审批通过/驳回、撤销及时间线仍待后续任务，见 `docs/05` 的 GAP-030。

## 本地运行

```bash
# 方式一：容器（含 PostgreSQL）
make up-min SVC=m2-room

# 方式二：宿主机（支持 IDE 断点调试）
make up-min SVC=postgres
make run-svc SVC=m2-room

# 检查运行版本与健康
make info
```

## 申请提交的运行配置

容器默认通过内部 HTTP 地址访问 D-identity、D-space 和 M1，可用
`D_IDENTITY_JWKS_URI`、`D_IDENTITY_BASE_URL`、`D_SPACE_BASE_URL`、`M1_BASE_URL` 覆盖。
这些依赖必须提供真实接口；只有 M2 健康并不意味着已经可以提交申请。

教室时长取 D-identity 的 `m2.room.<roomId>.max-booking-minutes`，合法范围为
60～2147483647 的整数分钟；60 是初始化值，不是读取失败时的回退值。
申请起止时间须为校区整点，传给 M1 的日期时间保留秒，并保持同一时刻。

开发初始化使用 `M2_DEMO_ROOM_ID` 和 `M2_DEMO_APPROVER_ID`，默认 0（关闭）。
启用前通过 D-space 和 D-identity HTTP 接口核实教室、人员及审批权限，再配置未入库的环境文件。
同一教室 ID 传给 D-identity 和 M2；启动时 Flyway 分别在自己的库补时长配置和单级流程。
已有配置不覆盖；教室已有任何流程历史时不再补写流程。test/prod 不使用这组 dev 种子。

M2 调用 M1 使用独立服务身份，不能用申请人令牌替代。
管理员输入文件、生成的服务口令及令牌须存于仓库外：父目录 0700，文件 0600。
使用已有工具发行，不授予无关权限；`PRIVATE_DIR` 指向本机实际的私有目录：

```bash
IDENTITY_ADMIN_FILE="$PRIVATE_DIR/admin.json" \
IDENTITY_CREDENTIALS_FILE="$PRIVATE_DIR/m2.json" \
IDENTITY_SERVICE=m2-room IDENTITY_USERNAME=svc.m2.dev.v1 IDENTITY_GRANTS='[]' \
make identity-service-issue ENV=dev
```

将发行结果的主体 ID 配为 M1 的 `M1_M2_SERVICE_SUBJECT`，通过 `make up-min SVC=m1-seat,m2-room`
应用运行配置。绑定冲突时不撤销或夺取已有账号，应使用该环境已有凭据。
然后续期并应用到 M2；工具输出 `M1_M2_SERVICE_TOKEN` 到受限 env 文件，只重建 M2：

```bash
IDENTITY_CREDENTIALS_FILE="$PRIVATE_DIR/m2.json" IDENTITY_APPLY=1 \
make identity-service-renew ENV=dev
```

若运行时使用独立 `ENV_FILE` 或自定义 JAR/秘密挂载，以上命令必须携带完整
`ENV_FILE` 和 `COMPOSE_FILES`，避免重建时丢失配置。JWT 有期限，续期后才会更新容器；
需要前台持续续期时可用同样参数运行 `make identity-service-watch`。
工具与正式发布边界见 `docs/31`、`docs/38`；本机开发联调不代表正式发布完成。

## 入库与降级边界

- 新申请通过全部校验后，在 M2 单一事务中写入申请、一个待审批节点、SUBMITTED 记录和成功回执，
  保存当时的时长值/版本、流程版本及指定审批人。响应不返回联系电话。
- 同一申请人以相同 `Idempotency-Key` 和内容重试，返回原 201 响应，不重复写入；
  同键不同内容返回 409。仍须通过本次身份和在线提交权限校验。
- 无有效身份返回 401；缺少提交权限返回 403；参数或超时长返回 400；
  无单级流程返回 409 `APPROVAL_CHAIN_NOT_CONFIGURED`；M1 判定冲突返回 409 `ROOM_TIME_CONFLICT`。
- 教室/配置读取失败、非法配置、M1 服务身份被拒绝或读取超时，返回 503 `UPSTREAM_UNAVAILABLE`，
  不写入新业务数据，不使用默认 60 放行。必要的只读调用有连接/读取超时及最多两次额外重试。
- 外部校验不占用本地写事务；成功回执可重放，但预校验不锁定座位，也不会提前向 M1 写占用。
  审批通过前复核、占用写回、通知和集中审计接入属于后续任务。

验证入口为 `make verify`；真实联调记录见 `docs/39-M2申请提交交付与联调验收.md`。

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
