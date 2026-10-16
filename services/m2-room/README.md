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

申请 / 多级审批 / 时间线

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
