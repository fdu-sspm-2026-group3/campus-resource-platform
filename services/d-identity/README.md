# d-identity —— D-identity RBAC 身份权限与审计

2026-11-28本人中心增量：GET/PUT `/api/d/identity/v1/me/profile`只允许当前启用普通
账号维护本人白名单字段。V8独立资料表、expectedVersion、受保护回执与最小留痕
同事务。手机邮箱未验证且仅本人返回；头像真实解码PNG/JPEG，最多100KiB/256×256。
POST `/me/password`校验当前密码，成功网页退出重新登录；已签发JWT按原TTL失效。
留痕失败503并回滚凭据和回执，真实PG七例通过；云端18次本人链路验证通过。
见docs84与ADR-0026。

2026-11-27产品体验增量：`GET /people/eligible`仅为当前审批/派单能力提供
合格普通人员的姓名与院系选择，不开放全量目录。`GET /people/labels`仅允许
当前注册m2-room/m3-ticket且JWT service、调用头和当前IDENTITY_AUTHORIZE_ANY一致，
每批解析最多32个唯一正整数，只返回启用普通账号id/displayName。
禁用、删除、服务账号和未知人员不返回姓名。业务记录关系由消费方先验证，
该接口不能被普通管理员或学生直接调用。见ADR-0025及docs82。

| 项 | 内容 |
|---|---|
| Owner | **G2 / P4** |
| 契约 | [`contracts/d-identity.v1.yaml`](../../contracts/d-identity.v1.yaml)（**唯一真源**，AGENTS.md R-08） |
| 基础路径 | `/api/d/identity/v1` |
| 数据库 | `db_d_identity_<env>`（**只能访问本库**，AGENTS.md R-05） |
| 端口（宿主机） | dev `18084` ｜ test `28084` ｜ prod `38084` |
| 容器内端口 | `8080` |
| 迁移脚本 | [`src/main/resources/db/migration/`](src/main/resources/db/migration/) |

## 当前交付状态

P4提供方代码、网页、凭据生命周期和本机开发验收已完成；逐项证据及消费方/发布边界见
[最终交付与验收](../../docs/38-P4最终交付与逐项验收.md)。下文各日期段保留分批历史。

## 本服务负责的接口

注册 / 登录 / me / JWKS / authorize / audit-events / configs

## 普通学生自主注册（REQ-D-018）

`POST /api/d/identity/v1/auth/register` 是公开入口，必需 `Idempotency-Key`，
正文只接受 `username`、`displayName`、`password`。账号为3–64位字母、数字、
下划线或连字符，首位须为字母或数字；密码至少12字符，UTF-8不超过72字节。
成功返回201和账号编号、账号名、显示名，不签发令牌；随后使用登录接口。

新账号只绑定有效内置STUDENT，院系为空。教师、审批、维修及管理权限由管理员
核实后维护，注册接口不接受角色或院系。学生角色配置异常时返回503并停止开通。
账号、角色、最小注册历史和首次回执原子提交，同键重试返回首次结果；
重放仍检查当前密码、启用及删除状态。重复或已删除账号名返回409。

新增V7注册预算表，不修改旧迁移。默认每600秒连接来源20次、全局100次，
可通过 `D_IDENTITY_REGISTRATION_SOURCE_LIMIT`、`D_IDENTITY_REGISTRATION_GLOBAL_LIMIT`、
`D_IDENTITY_REGISTRATION_WINDOW_SECONDS` 配置。来源摘要使用独立HMAC保护，
不保存明文IP；拒绝请求也计数。来源使用实际连接地址，不信任转发头，
反向代理下同一代理共享来源预算，正式开放前应按流量配置。

界面 `/register` 不携带浏览器旧令牌，保留已有会话；确认密码、稳定重试意图、
成功清空口令均纳入身份网页门禁。真实PostgreSQL/HTTP测试10项通过，
覆盖并发、原子回滚、权限注入、角色异常、重放及来源限流。邮箱验证、
密码找回和学校统一身份认证没有接入供应方，本轮不宣称已核验校园身份。

## 查询当前账号（REQ-D-002）

`GET /api/d/identity/v1/me` 接收 `Authorization: Bearer <accessToken>`，无请求体。
身份服务只使用已验证登录凭证中的用户编号（`sub`），不会根据请求参数查询其他人。

响应沿用登录结果中的 `user` 结构：用户编号、账号名、展示名、院系编号、当前角色与权限。
未分配院系时 `departmentId` 为 `null`。资料和授权从数据库读取，旧令牌不会使这个接口返回过时的角色或权限。
账号停用返回 403（`ACCOUNT_DISABLED`）；凭证无效、账号不存在或已删除返回 401（`UNAUTHENTICATED`）。

## 动态权限查询（REQ-D-003）

`POST /api/d/identity/v1/authorize` 供业务模块判断当前用户是否拥有某项权限。
以 M2 提交教室申请为例：将已登录申请人的原始凭证放在
`Authorization: Bearer <accessToken>`，`Content-Type` 用 `application/json`，
`subjectId` 使用凭证里的用户 ID（`sub`，在请求体中写为整数）。例如：

```json
{"subjectId": 1024, "permission": "ROOM_BOOKING_SUBMIT", "resource": {"roomId": 7}}
```

有权限和没有权限均返回 HTTP 200；调用方根据响应中的 `allowed` 决定是否继续。
`reason` 是判定说明，`matchedRoles` 列出该用户当前的有效角色。
接口每次从身份数据库读取当前权限，撤销授权后无须重新登录即可看到拒绝结果。

- 400：请求体错误；401：缺少或使用无效登录凭证；403：缺少查询该主体的当前权限或可信服务证明。
- `X-Caller-Service` 只是调用方标记，不能证明身份或放行跨用户查询。
- `resource` 是可选上下文，本接口只查权限码；业务服务仍须检查指定教室、审批节点等资源条件。
  审批人枚举仍由业务服务定义；受控跨用户查询与专用服务发行见后文。
- 只读查询，无须 `Idempotency-Key`。调用失败时，业务模块不可将失败当作允许。

## 本地运行

```bash
# 方式一：容器（含 PostgreSQL）
make up-min SVC=d-identity

# 方式二：宿主机（支持 IDE 断点调试）
make up-min SVC=postgres
make run-svc SVC=d-identity

# 健康检查 / 接口文档
curl http://localhost:18084/actuator/health
open http://localhost:18084/swagger-ui.html
```

## 提交顺序（AGENTS.md R-42 / docs/10）

每个功能都按 **四段式** 拆分，禁止把契约 / 测试 / 实现 / 文档塞进一个提交：

```
contract(d-identity)  →  test(d-identity)  →  feat(d-identity)  →  docs(...)
     改契约              失败测试(红)          实现(绿)         状态记录
```

**测试提交必须早于实现提交**——这是"测试先行"唯一的可验证证据。
`test` 提交的 diff 中若出现 `src/main/`，CI 会以 `C-09` 拦截（防"先写完再事后拆分"）。

## 本服务在关键路径上的位置

见 [`docs/10-实施序列与提交剧本.md`](../../docs/10-实施序列与提交剧本.md) §3。

> ★ **本服务是全组关键路径的起点**：`G2-05`（角色权限）、`G2-07`（登录 + JWKS）、
> `G2-09`（配置中心）交付前，其余 4 个服务的鉴权与配置读取都无法开工。


## 分层约定（AGENTS.md §6）

```
com.fudan.csp.didentity
├── api/               Controller 与 DTO（不得写业务逻辑）
├── application/       Service / 用例编排
├── domain/            领域模型与业务规则（可测性最高，变异测试目标）
└── infrastructure/    持久化、外部调用（Repository、HTTP 客户端）
```

- 对外 DTO 与数据库 Entity **必须分开**，禁止把 Entity 直接序列化为响应。
- Controller 里禁止写业务逻辑；Repository 里禁止写业务规则。
- 时间相关逻辑必须注入 `Clock`，不得直接 `LocalDateTime.now()`（R-21）。

## 教室申请时长配置（G2-15-C1 / REQ-D-005）

每间教室的键为 `m2.room.<roomId>.max-booking-minutes`。
读取返回当前值和版本；写入仅接受 60～2147483647（含边界）的 JSON 整数分钟，
例如 `{"value":120}`。小数、字符串、布尔、null 和越界返回 400 INVALID_ARGUMENT，
不改变原值、版本、修改历史或占用幂等键。管理员可改正请求后使用原键重试。
其他配置键仍按各自类型保存，不将全部配置强制为整数。

PUT 只修改已有键，缺失返回 404 CONFIG_KEY_NOT_FOUND。
60 是初始化值，不是 M2 依赖失败时的默认放行值。
M2 仍须按相同范围检查读取结果，并将配置键、版本和值保存到申请快照。

真实验证：RoomDurationConfigHttpTest 共 19 项；
实现前 12 项非法输入错误返回 200，之后同一测试全部通过。

### 演示教室初始化（G2-15-M1）

2026-11-25 通过本机 D-space 的真实 HTTP GET /rooms 确认：
`3 号楼 201` 对应 `roomId=2`，active=true。
本机启动可用 `M2_DEMO_ROOM_ID=2 make up-min ENV=dev SVC=d-identity`。
参数默认 0（禁用）；其他环境必须先通过 D-space 确认自己的编号，不复用示例 7。

新增 repeatable 脚本只在名称以 `_dev` 结尾的身份数据库中插入该房间的 60 分钟配置，
不在 test/prod 假设教室存在，不覆盖旧值、版本、操作者或时间。
隔离 PostgreSQL 的 RoomDurationSeedTest 验证初始化、两次原始 SQL 重放逐列不变、
管理员改成 120 后保持值和版本，以及生产命名数据库不插入该键。

## 可信审计和服务身份（ADR-0009）

管理员可调用 `POST /api/d/identity/v1/admin/service-accounts`，
提交 username、至少 12 字符的 password、service、permissions。
service 为 m1-seat、m2-room、m3-ticket、d-space 或 d-notify；
审计上报显式分配 AUDIT_SUBMIT。该入口仅允许当前拥有 IDENTITY_MANAGE 的有效用户。
GET 同路径列出有效绑定；DELETE /{id} 撤销并停用账号。写请求使用 Idempotency-Key。
响应和创建回执均不含明文口令。部署凭据不写入仓库。

服务使用既有 auth/login 登录，签发令牌含当前 service 绑定。
POST /audit-events 必须同时满足有效凭证、当前 AUDIT_SUBMIT、有效绑定、
签名的 service、X-Caller-Service 和事件 service 一致。普通用户不能代报。
事件保存进持久收件箱、提交事务后才返回 202；后台投影至查询表。
同事件同内容重放仍为 202；冲突返回 409，失败事务不会占用新键。
数据库投影失败后保留事件；进程恢复或下次扫描可继续，不依赖内存去重。

GET /audit-events 需要当前 AUDIT_READ 权限，支持时间 [from,to)、服务、用户和资源交集筛选；
page 从 0 开始，size 最大 100，按事件时间降序和 eventId 升序稳定分页。
before/after 不接收口令、令牌、密钥或未裁剪联系方式字段，嵌套最多 32 层。
账号停用、权限或服务绑定撤销后，旧令牌也不能继续上报。

2026-11-25 实际验证：由管理接口发行 m1-seat 和 d-space 两个独立身份，
真实登录上报、重复上报、查询恰好一条以及冲突 409 均通过；
D-space 教室状态修改 → 自有队列 → 独立凭据 → D-identity 查询链路通过，
随后通过 D-space 接口恢复教室原状态。仅在本机 dev 执行，不代表生产部署。
本地凭据仅保存在操作者私有目录。令牌按现有时限过期后需重新登录取得，不提供固定服务口令。


### 受控跨主体权限查询（REQ-D-003）

普通用户仍能查询本人。查询其他主体必须具备当前有效的
IDENTITY_AUTHORIZE_ANY 权限，自定义角色也可获得该精确权限。
注册服务必须同时提供登录签发的 service 声明、当前有效服务绑定、
相同的 X-Caller-Service；普通用户伪造标头不能越权。服务发行入口可只授予
IDENTITY_AUTHORIZE_ANY，不要求与 AUDIT_SUBMIT 绑定。

权限撤销、账号停用和服务解绑不需等待旧令牌过期；无效目标统一返回
allowed=false 及空 matchedRoles。resource 参数不授予教室/审批节点资格，
M2 仍须核对当前节点指定用户，不能把返回角色作为候选审批人列表。

真实 PostgreSQL/HTTP：新增 8 项场景实现前 7 项失败，实现后 8 项通过；
原本人授权 6 项回归保持通过，同一新增测试文件哈希未变化。

补充实际 dev HTTP 验收：通过管理接口发行只含跨主体查询权限的临时 M2 服务账号，
真实登录后可查询学生提交权限；错误调用方名称返回 403，撤销后旧令牌立即返回 403。
验收结束已通过接口撤销临时服务绑定，不占用 M2 的有效服务身份。

## 签名密钥与重启恢复（ADR-0010 / REQ-D-002）

dev Compose 把签名私钥保存在独立 csp-dev-identity-keys 卷，
路径 /home/csp/.csp/identity/signing.jwk。首次创建，普通重启读取同一文件，
不更换 kid，不提前撤销未到期令牌。宿主机 dev 默认使用用户目录下同一相对路径。
目录须 0700，文件须 0600 或只读 0400；禁止符号链接，至少 RSA 2048 / RS256。
仓库、HTTP 公钥接口、日志和回执均不包含私钥。

test/prod 不自动生成。通过 D_IDENTITY_JWT_KEY_FILE 指定容器内秘密文件，
用部署方额外的 Compose 文件经 COMPOSE_FILES 挂载受限目录；实际文件不入库，
也不复用 dev 卷。未提供、损坏、权限不合适或只有公钥时启动失败。
当前命名卷保障仅适用于 dev，不宣称 test/prod 已部署或已完成秘密发行流程。

测试使用 profile 专属隔离配置，既不读取也不创建开发者的持久密钥。
9 项密钥回归先全部失败后通过；额外真实 PostgreSQL 上下文回归复现并修复
profile 优先级导致的开发秘密文件误用。

实际 dev 验收：重启前登录，重启后 kid 不变，原令牌可读 /me 及执行受控跨主体查询。
再次重启身份服务期间，D-space 用缓存公钥完成教室状态修改并返回 200，
待发审计在身份恢复后自动补交且只查询到一条；原教室状态已通过接口恢复。

稳定密钥不延长令牌有效期。服务令牌仍有期限，须以新登录意图重新签发并刷新秘密配置。
显式替换文件或删除开发密钥卷会撤销旧签名；无中断轮换的旧公钥保留窗口、
部署发行工具和其余消费方故障联调仍需后续交付。

## 管理目录（REQ-D-001/006，ADR-0011）

/admin/departments、/admin/roles、/admin/permissions 支持有界 GET 分页、POST 创建、
PUT /{id} 修改名称/描述、DELETE /{id} 软删除。code 唯一不可改，删除后也不复用。
所有操作检查当前 IDENTITY_MANAGE；写入支持作用域幂等并保存最小变更历史。
内置角色/权限不能删除；仍被未删除用户引用的院系不能删除；
删除自定义授权会同步撤销绑定，且不能移除最后一名启用的普通身份管理员。

9 项目录测试覆盖完整 HTTP 事务与真实 PostgreSQL：每例重建独立测试库，
失败响应后的数据库已经回滚，不用外层测试事务掩盖回滚边界。
用户、绑定和历史接口已由 PR65 交付；管理网页的实际证据见下文。

## 用户、授权绑定与最小管理历史（REQ-D-001/006）

/admin/users 支持分页、新建、单项读取、修改资料/口令/状态和软删除；
/admin/users/{id}/roles 整组替换角色；
/admin/roles/{id}/permissions 读取或整组替换权限。
/admin/changes 按资源种类/编号交集筛选并有界分页。
所有入口要求当前 IDENTITY_MANAGE。普通用户入口排除服务账号，
服务角色只允许发行入口定义的权限子集，也不能绑定给普通用户。

新普通用户口令至少12个字符，UTF-8不超过72字节，只存BCrypt。
修改历史记录操作者、旧值、新值及是否换过口令，不记录实际口令、哈希或令牌。
服务发行和撤销也留存最小管理历史，重复操作不重复留痕。
启用状态、授权替换及时影响身份服务查询；已有业务令牌在消费方的失效时间
仍遵循各消费方的本地验签/当前状态策略，不宣称跨全系统立即撤销。

配置读写也检查当前账号状态，写操作在事务内查询当前 SYSTEM_CONFIG_WRITE。
撤权后旧令牌不能写，新授予后原令牌无需重登录即可写；
相同配置请求键在读回执前使用数据库锁串行化，并发重复只更新一次版本/历史。
配置请求必须只含 value，任意JSON配置仍允许显式null，教室分钟键按专门规则校验。

真实HTTP/PG新增23项通过：用户/绑定/历史13项，配置当前权限及输入10项；
包括并发自停用只留一名管理员、并发同意图配置只递增一次。
权限目录冻结、生命周期发行说明及最终联调继续单独验收；管理网页证据如下。

补充真实 dev HTTP：经接口建立临时院系、角色、权限、用户并登录；
新权限允许，角色撤销后原令牌立即拒绝，账号停用后 /me 拒绝。
查询到对应三条最小用户历史且不含口令；全部临时资源已通过 API 软删除，
未修改演示管理员授权。完整 make verify 已通过，全仓 573 项（身份150）无失败/错误/跳过。


## 身份管理网页（REQ-D-001/005/006）

入口 /admin/identity，未登录跳转 /login；每次受保护路由导航按当前 /me 权限判定，
不以角色名猜测身份。用户、院系、角色权限、服务账号、系统配置、操作审计、
管理历史共七个面板；所需权限分别为 IDENTITY_MANAGE、SYSTEM_CONFIG_WRITE、AUDIT_READ。
自定义角色获得对应权限也能访问。后台始终重新检查当前身份和授权。

表单按一次修改意图保留请求键，重复点击复用在途请求，同内容失败重试复用键，
编辑内容后生成新键。用户资料与角色分属两个 API，部分成功时明确提示后续失败。
服务凭据仅在本次发行完成后保留于面板内存，可下载后清除；不展示 JWT 或哈希。
服务角色通过真实 serviceOwned/roleId 元数据识别，不按名称前缀推断。

统一登录态也适配旧座位和报修入口：退出会清除共用身份资料，旧异步响应不能覆盖新会话。
身份不可用时管理路由拒绝进入；已有学生会话仅保留页面入口，业务写入仍由服务授权，
不将前端缓存当作放行依据。

验收详情见 docs/23-P4管理网页验收记录.md。实际网页创建临时院系、角色、权限及用户、
新用户登录和越权拒绝、资料及启用状态维护、配置非法拒绝/修改/恢复、审计及历史筛选均通过；
375px 下整页不溢出，表格在容器内滚动。临时资源已软删除，教室2配置已恢复60。

## 持久存储不可用与默认部署窗口

身份仓储均通过JdbcTemplate访问；事务明确采用JdbcTransactionManager，
避免无实体的JPA事务在连接断开时掩盖应用错误。数据库资源不可用、查询超时、
事务无法开始，以及回滚包装的原始资源故障返回503 UPSTREAM_UNAVAILABLE，
不返回成功接收，也不暴露SQL/堆栈；程序错误仍500，业务冲突仍按原错误码返回。

AuditDatabaseRecoveryHttpTest使用真实HTTP端口和独立PG容器：先202正常接收，
暂停容器复现原500后修复为503，恢复后相同事件/请求键重试202，
两次投递扫描只有一条审计记录。故障不操作本机开发或其他环境的数据库。

约定deploy.window默认JSON字符串"20:00-22:00"现由新增
R__seed_deployment_window.sql初始化，ON CONFLICT DO NOTHING。
DefaultConfigSeedTest先两项因缺键失败，新增种子后验证默认类型/值、
两次原始SQL重放逐列不变、管理员改值及版本元数据保持。
这是配置默认值，不表示生产部署已获批准或定时部署已经接入。

内置权限目录及六角色默认矩阵见 docs/25-P4权限目录v1.md。

## 完整服务口令与离线密钥命令（ADR-0012）

服务发行仍接受12～128个Unicode字符。超过72个UTF-8字节时，
采用有域标识的SHA-256摘要再BCrypt，并保存版本标识，完整尾部参与校验；
短BCrypt和现有短演示口令保持兼容。普通用户入口原有72字节限制保持。
旧未标识BCrypt遇到长输入拒绝，无法从旧哈希推断原始尾部；
旧长口令服务身份须管理员撤销后用新用户名重发，不宣称无感兼容。

ServicePasswordHttpTest七项真实PG/HTTP中，修复前六项失败：
长口令不同尾部错误登录成功、72字节口令可追加后缀、6个emoji误当12字符、
合法80字符多字节口令被拒。修复后全绿，既有身份完整回归161项通过。

先make build-java构建；随后在WSL/Linux按环境选择仓库外独立秘密目录：
`IDENTITY_KEY_FILE="$HOME/.csp/identity-test/signing.jwk" make identity-key-init`
以及同路径的make identity-key-inspect。不同环境使用不同目录/文件。
命令离线运行，不启动Spring或数据库，只输出KEY_READY和公开kid。
init保留已有有效文件；损坏/不安全文件返回INVALID_KEY_FILE，不覆盖或输出内容。
inspect不创建缺失文件。依SigningKeyFile执行0700目录/0600或0400文件、
无符号链接和RSA配对校验。不得将目录指向Git或与服务口令混放。

部署时将专用密钥目录只读挂到容器的专用0700父目录，并设置
D_IDENTITY_JWT_KEY_FILE为容器内路径。当前镜像csp用户须有读取权限；
test/prod不自动补缺失秘密，不直接复用dev卷。发布/挂载按各环境配置另行验收。
显式换钥遵循ADR-0010，会撤销旧签名；没有自动双公钥重叠窗口。
服务发行/下载导入、到期重新登录、秘密文件更新和前台自动续期已交付，
操作及显式换钥流程见 docs/31-P4凭据更新与显式换钥操作.md。


## 服务凭据工具的实际验收

make identity-service-issue/import/renew/revoke/watch以及identity-apply-token
使用受限输入文件，失败重跑保留发行/撤销意图，不打印原口令或JWT。
每轮登录新键，核对当前主体、签名服务和有效期，再逐文件原子替换；
M1/D-space审计环境可选择应用并等待健康，完整保留当前Compose覆盖。

真实Make/Python/HTTP/PG验收覆盖6秒JWT提前续期、过期401、审计持久接收、
撤销403与本地秘密清除；另验证两个实际应用上下文中的显式换钥和原服务重新登录。
本机dev发行/撤销、下载格式导入、实际容器更新和D-space审计去重通过。
24项传输/文件/应用/挂载回归通过，包括身份503后保留原文件再恢复、
环境与输入路径隔离、显式清空旧环境令牌、嵌套Make保留JAR覆盖。
详见docs/30任务卡、docs/31操作和证据。其他消费用途及生产部署继续按各owner接线验收。

## 回执请求摘要与独立秘密（ADR-0013）

登录、服务发行及管理操作共用回执，以独立随机32字节秘密包装请求摘要。
V5登记保护版本及公开指纹绑定，启动在HTTP服务前事务化包装历史摘要，原响应不变。
登录在验证凭据后取得数据库事务锁，保证并发重试也返回首次相同响应。

dev新库可首次生成/home/csp/.csp/identity-receipts/mac.key，test/prod要求预置。
已有绑定时缺失或不匹配秘密拒绝启动，不能静默替换。随数据库备份保管此独立秘密；
普通重启和显式换JWT的RSA均保留它。

make identity-receipt-key-init/identity-receipt-key-inspect通过IDENTITY_RECEIPT_KEY_FILE选路径，
离线预置/校验只输出公开指纹。只读挂载见docker-compose.identity-receipt-key.yml、
IDENTITY_RECEIPT_KEY_DIRECTORY；文件名mac.key，700目录、600/400文件，所有者为身份进程UID。
新旧摘要提供方不能混跑，回退须使用理解保护格式的版本。
证据及恢复说明见docs/33-P4回执保护与并发验收.md。

### M1配置读取与审计令牌同步（任务卡34）

凭据工具为M1同时更新D_IDENTITY_AUDIT_TOKEN与M1_CHECKIN_CONFIG_TOKEN，
一次环境文件锁/原子替换写入相同令牌；撤销显式清空两者。
应用M1覆盖前要求两个槽都存在且相同，允许同时为空；旧单槽文件先renew再apply。
父进程陈旧配置令牌会被清除，不覆盖受限文件中的新值。
现有服务身份授权不变，配置读取使用已有有效身份规则。
见docs/35-P4配置读取凭据接线验收.md；本块不接线通知凭证或修改M1业务逻辑。
