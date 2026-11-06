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

---

## 渠道能力与降级约定（ADR-0003 / REQ-D-017）

| 渠道 | 状态 | 说明 |
|---|---|---|
| `LOG` | ✅ 可用 | 基线兜底，任何环境都有。消息**本体落库**，不只写日志 |
| `EMAIL` | ⬜ 未实现 | 待 G3-32。`GET /channels` 会报告 `enabled=false` |
| `WECHAT` | ⛔ 不实现 | 学生端为 Web（ADR-0006），无天然载体 |
| `AUTO` | ✅ 路由 | 按 `priority` 升序取第一个**有实现**的渠道 |

**调用方必须遵守的一条：通知失败不得阻断业务主流程（REQ-D-017）。**

本服务在渠道不可用时返回：

```
HTTP 503
{ "code": "CHANNEL_UNAVAILABLE", "message": "渠道不可用：EMAIL，调用方应降级且不阻断主流程（REQ-D-017）" }
```

调用方的正确做法是**记本地待发队列、继续完成自己的业务事务**，
而不是把异常抛回给用户、或回滚已经成功的预约/审批/工单。

**怎么判断该传哪个渠道**：先调 `GET /api/d/notify/v1/channels`，
选 `enabled=true` 的；不确定就传 `AUTO`（或干脆省略，默认为 `AUTO`）。

> `enabled` 是 **配置开关 ∧ 已有实现** 的交集，不是单纯回显配置。
> 这样调用方不会选中一个"配置打开但必然 503"的渠道。

### 关于 `LOG` 这个名字

它容易让人以为"消息丢了，只在日志里"。实际上：

- 消息完整落库到 `notify_message`（含渲染后的标题与正文）
- 可通过 `GET /messages`、`GET /messages/{id}` 反查
- 管理端 `/admin/notify` 的"发送记录"页读的就是这份数据

所以它是**可追溯的基线渠道**，不是空实现。

---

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
