# d-space —— D-space 空间与座位主数据

| 项 | 内容 |
|---|---|
| Owner | **G1 / P2** |
| 契约 | [`contracts/d-space.v1.yaml`](../../contracts/d-space.v1.yaml)（**唯一真源**，AGENTS.md R-08） |
| 基础路径 | `/api/d/space/v1` |
| 数据库 | `db_d_space_<env>`（**只能访问本库**，AGENTS.md R-05） |
| 端口（宿主机） | dev `18085` ｜ test `28085` ｜ prod `38085` |
| 容器内端口 | `8080` |
| 迁移脚本 | [`src/main/resources/db/migration/`](src/main/resources/db/migration/) |

## 本服务负责的接口

教室 / 座位 / 开放时间 / 可用性

## 本地运行

```bash
# 方式一：容器（含 PostgreSQL）
make up-min SVC=d-space

# 方式二：宿主机（支持 IDE 断点调试）
make up-min SVC=postgres
make run-svc SVC=d-space

```

## 提交顺序（AGENTS.md R-42 / docs/10）

每个功能都按 **四段式** 拆分，禁止把契约 / 测试 / 实现 / 文档塞进一个提交：

```
contract(d-space)  →  test(d-space)  →  feat(d-space)  →  docs(...)
     改契约              失败测试(红)          实现(绿)         状态记录
```

**测试提交必须早于实现提交**——这是"测试先行"唯一的可验证证据。
`test` 提交的 diff 中若出现 `src/main/`，CI 会以 `C-09` 拦截（防"先写完再事后拆分"）。

## 本服务在关键路径上的位置

见 [`docs/10-实施序列与提交剧本.md`](../../docs/10-实施序列与提交剧本.md) §3。

> ★ 教室与座位查询（`G1-04`）、开放时间（`G1-07`）**全组都依赖**。


## 分层约定（AGENTS.md §6）

```
com.fudan.csp.dspace
├── api/               Controller 与 DTO（不得写业务逻辑）
├── application/       Service / 用例编排
├── domain/            领域模型与业务规则（可测性最高，变异测试目标）
└── infrastructure/    持久化、外部调用（Repository、HTTP 客户端）
```

- 对外 DTO 与数据库 Entity **必须分开**，禁止把 Entity 直接序列化为响应。
- Controller 里禁止写业务逻辑；Repository 里禁止写业务规则。
- 时间相关逻辑必须注入 `Clock`，不得直接 `LocalDateTime.now()`（R-21）。


## 当前交付边界（2026-11-18）

代码基线 `3eb4f12` 有 5 个 GET 查询和 1 个可用性 PUT，**不代表全部管理写接口完成**。房间创建/修改/注销、批量登记及修改座位仍见 GAP-024；当前字段与唯一约束的兼容性分歧继续跟踪 docs/13。

[健康检查](http://localhost:18085/actuator/health)和[接口文档](http://localhost:18085/swagger-ui.html)仅在对应服务启动后可访问；检查服务版本使用 `make info`。

## 房间可用性与降级

`PUT /api/d/space/v1/rooms/{roomId}/availability` 要求 JWT 中的 `SPACE_ADMIN` 权限及 `Idempotency-Key`，请求体是 `active` 和非空白 `reason`。示例请求体：`{"active":false,"reason":"考试占用"}`。

修改立即维护 `Room.active`；不改开放规则、座位或注销标记，不释放 M1/M3 阻断。键按操作者隔离，同请求重放首次响应，不同请求返回 409。数据库同时保存房间状态、响应回执和审计待发事件。

D-identity 不可达或拒绝审计时，已成功的房间修改不会回滚。后台保留事件并重试，只把 202 作为可靠接收确认；这不等于对端最终查询可见。连接 1s、读取 3s，最多两次即时重试，之后默认延后 30s；重启续投仍使用同一事件 ID。

## 审计配置

| 环境变量 | 默认值 / 含义 |
|---|---|
| `D_IDENTITY_BASE_URL` | `http://d-identity:8080/api/d/identity/v1` |
| `D_SPACE_AUDIT_TOKEN` | 空；注入获授权的 d-space 服务凭据，禁止入库或提交 |
| `D_SPACE_AUDIT_SCHEDULING_ENABLED` | `true` |
| `D_SPACE_AUDIT_POLL_MS` | `30000` |
| `D_SPACE_AUDIT_RETRY_SECONDS` | `30`，必须大于 0 |

[.env.example](.env.example)只是变量示例，**不会自动加载**。必须将变量注入 d-space 进程/容器；当前 Compose 尚未接入新审计变量。未配置 token 或关闭调度时，事件保留 PENDING，业务仍能成功。真实审计端点和服务身份需与 G2 配合，不要复用其他服务身份冒充 d-space。

## 本轮验证与待办

```bash
make test MVN='./mvnw -pl services/d-space -am'
make verify
```

`3eb4f12` 的 D-space 56 项、全仓 368 项测试通过；审计接收方为真实 HTTP 测试服务器。运行时契约冒烟因服务未部署未执行，本地 C-01 因缺少 Node 跳过。真实服务端点、环境注入、非作者评审及部署验证尚未完成，不将本地结果写成整栈通过。

提交、红绿证据、联调负责人和关闭条件见 [本轮交付记录](../../docs/17-D-space可用性维护交付与验收.md)。
