# d-notify —— D-notify 通知服务

| 项 | 内容 |
|---|---|
| Owner | **G3 / P6** |
| 契约 | [`contracts/d-notify.v1.yaml`](../../contracts/d-notify.v1.yaml)（**唯一真源**，AGENTS.md R-08） |
| 基础路径 | `/api/d/notify/v1` |
| 数据库 | `db_d_notify_<env>`（**只能访问本库**，AGENTS.md R-05） |
| 端口（宿主机） | dev `18086` ｜ test `28086` ｜ prod `38086` |
| 容器内端口 | `8080` |
| 迁移脚本 | [`src/main/resources/db/migration/`](src/main/resources/db/migration/) |

## 本服务负责的接口

messages / templates / channels

## 本地运行

```bash
# 方式一：容器（含 PostgreSQL）
make up-min SVC=d-notify

# 方式二：宿主机（支持 IDE 断点调试）
make up-min SVC=postgres
make run-svc SVC=d-notify

# 健康检查 / 接口文档
curl http://localhost:18086/actuator/health
open http://localhost:18086/swagger-ui.html
```

## 提交顺序（AGENTS.md R-42 / docs/10）

每个功能都按 **四段式** 拆分，禁止把契约 / 测试 / 实现 / 文档塞进一个提交：

```
contract(d-notify)  →  test(d-notify)  →  feat(d-notify)  →  docs(...)
     改契约              失败测试(红)          实现(绿)         状态记录
```

**测试提交必须早于实现提交**——这是"测试先行"唯一的可验证证据。
`test` 提交的 diff 中若出现 `src/main/`，CI 会以 `C-09` 拦截（防"先写完再事后拆分"）。

## 本服务在关键路径上的位置

见 [`docs/10-实施序列与提交剧本.md`](../../docs/10-实施序列与提交剧本.md) §3。

> ★ **LOG 渠道（`G3-04`）必须最先交付**：它让 M1/M2 不必等真实邮件服务即可联调，
> 是全组解阻塞的关键设计。


## 分层约定（AGENTS.md §6）

```
com.fudan.csp.dnotify
├── api/               Controller 与 DTO（不得写业务逻辑）
├── application/       Service / 用例编排
├── domain/            领域模型与业务规则（可测性最高，变异测试目标）
└── infrastructure/    持久化、外部调用（Repository、HTTP 客户端）
```

- 对外 DTO 与数据库 Entity **必须分开**，禁止把 Entity 直接序列化为响应。
- Controller 里禁止写业务逻辑；Repository 里禁止写业务规则。
- 时间相关逻辑必须注入 `Clock`，不得直接 `LocalDateTime.now()`（R-21）。
