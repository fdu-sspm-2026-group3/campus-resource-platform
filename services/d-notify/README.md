# d-notify —— D-notify 通知服务

2026-11-27体验增量：站内通知可返回可信businessTarget。仅从已核实来源服务、
模板和业务键的已保存变量提取安全正整数目标，未知键/错误来源/溢出不生成链接。
页面按当前能力进入对应业务详情，对象归属仍由目标服务检查；渠道/偏好故障
不清空已取得收件箱。新截止模板使用checkinDeadline，重复种子不覆盖管理员编辑。
站内可见与外部邮件实际送达分别验收，部署状态见docs82。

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

## 模板占位声明与发送校验（REQ-D-014）

管理新建/修改模板时，subject/body 中的 `${[A-Za-z0-9_]+}` 占位符必须全部在
`variables` 中声明，匹配区分大小写，保留数字开头和下划线。额外声明允许，
发送方仍须提供其非空白值；其他占位形态保持普通文本，不扩展 v1 语法。
漏声明返回已有 `400 INVALID_ARGUMENT` / `details.undeclared`，模板不保存。
合法模板的请求缺值仍返回 `400 TEMPLATE_VARIABLE_MISSING` / `details.missing`。

新发送也检查已存模板，不能用本次请求附带的未声明变量绕过校验，拒绝时不生成消息或
投递记录。渲染器本身对缺值拒绝，避免静默生成半成品。既有消息同体重放先返回首次结果，
不重新校验后来修改的模板；已受理排期、历史正文和旧幂等指纹不回填或重渲染。
现有非法模板需管理员通过原 PUT 接口显式修正，校验没有新增迁移或自动修复数据。

本轮真实 PG/HTTP 定向 55、完整 D-notify 148、通知工具 8 个测试全绿；
过程、Make 环境前置及原始失败证据见
[独立修复记录](../../docs/47-通知模板变量一致性修复.md)。本轮仅 Java/契约/文档改动，
不涉及浏览器或云运行验收。

## 身份与消息归属（2026-11-25）

### 模板写入可选幂等（REQ-D-014 / R-12）

POST/PUT 模板接口可携带1～128字符、非空白的 `Idempotency-Key`。当前 NOTIFY_ADMIN
先于回执查询检查；回执按当前用户/CREATE或UPDATE/模板码/key隔离，撤权后无法重放。
同scope/key同体返回持久的首次完整JSON与原状态（创建201、修改200），不更新模板或
updatedAt，不覆盖后来编辑；异体沿用409 IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY。
指纹覆盖文案及声明数组，UPDATE含enabled；省略/null与显式true/false区分。

V8独立新增receipt表，原模板和种子不回填。数据库意图锁与模板行锁协调并发，
业务写入和首响应同事务。不同key的修改在行锁后读取最新状态，省略enabled保留最新值；
完整PUT显式字段按串行提交顺序生效，无revision/If-Match离线陈旧表单检测。
无key保留原v1行为，不代表无key旧调用已满足严格R-12。
取消通知仍遵守原CANCELLED→409契约，未在本轮改变。

管理端模板页复用统一HTTP；失败同体再次点击保持key，修改请求内容或打开新表单换key，
成功后丢弃，不自动重试。模块163、定向48、实际Vue2及typecheck通过；
一次UCG Quick返回空findings/unconfirmed且无Manifest，不能称审查通过，AGENTS自动追加已恢复。
完整证据及独立Make/CI接线说明见
[任务与验收](../../docs/47-通知模板写入幂等任务与验收.md)。

接口使用 JWKS 本地验签，校验签发方、有效期及正整数主体；健康和接口文档仍可访问。
配置 `D_IDENTITY_BASE_URL`、`D_IDENTITY_JWKS_URI`、`D_IDENTITY_JWT_ISSUER`，
默认使用 Compose 内身份服务地址及 `csp-d-identity` 签发方。
用户通过 `/me` 获取当前权限，模板写操作要求当前 `NOTIFY_ADMIN`，旧令牌权限不作为授权。
M1/M2/M3 使用注册服务令牌和一致的 `X-Caller-Service`，在线 `/authorize`
校验已有 `AUDIT_SUBMIT` 能力及服务绑定。身份无法确认返回 `503 IDENTITY_UNAVAILABLE`，
不受理、不保存、不投递；调用方保留自己的待发队列，业务无需回滚。

| 主体 | 消息发送 | 消息读取 | 取消定时消息 |
|---|---|---|---|
| 普通用户 | 拒绝 | 仅本人收到的消息；不返回同批其他收件人及地址 | 拒绝 |
| 注册 M1/M2/M3 服务 | 允许 | 仅自己创建的消息，包括幂等重放 | 仅自己创建的消息 |
| 当前 NOTIFY_ADMIN 用户 | 由业务服务发送 | 全量 | 允许 |

来源由认证主体写入 `source_service`，不从 `bizKey` 猜测。V4 新迁移保留旧消息来源为 NULL；
服务无法重放或取消来源未知的历史记录，管理员可查询及取消仍为 SCHEDULED 的消息。
上线前须盘点历史定时提醒及旧待发队列，通过管理入口处理，不能自动认领未知记录。
账号或权限撤销、身份依赖故障、跨用户/跨服务读取与重放均有真实 HTTP/JWKS/PG 回归。
学生通知中心、真实 EMAIL 和部署送达验收仍未完成，LOG 入库不代表用户已收到。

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
