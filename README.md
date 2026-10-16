# 校园资源服务平台（Campus Space Platform）

> 复旦大学《软件过程管理与工程伦理》课程实践项目（PJ）
> **评分重点不是功能数量，而是开发过程的可追溯性与工程质量。**

---

## 30 秒上手

```bash
git clone <repo-url> && cd campus-space-platform

make doctor          # 预检 Docker / Java / Node / 端口占用
make env-init        # 生成三套环境的 .env
make up              # 起全栈（6 服务 + PostgreSQL + 前端，共 8 个容器）

make info            # 确认 6 个服务都起来了、版本是什么
open http://localhost:18080
```

首次 `make up` 要构建 6 个 Java 镜像，**大约 5~15 分钟**（取决于网络）。之后增量构建很快。

常用目标见 `make help`。

---

## 三种开发运行模式

根据你的场景选择一种，**不需要切换目录到子项目**（根目录 `make` 管一切）：

### 模式 1：全容器（最简单，适合验收联调）

```bash
make up        # 起 8 个容器：6 服务 + PostgreSQL + nginx
make health    # 确认全部 UP
open http://localhost:18080   # 前端 + API 统一入口
```

- 前端也是容器化的，**不需要本地装 Node.js**
- 首次构建约 5~15 分钟（下载 Maven 依赖），之后增量很快
- 改代码后需 `make build && make up` 才能生效（无热更新）

### 模式 2：混合开发（最常用，前端热更新 + 后端容器）

```bash
# 终端 1：根目录
make up        # 起后端 6 服务 + Postgres + nginx

# 终端 2：web/ 目录
cd web
npm install    # 首次
npm run dev    # Vite dev server，http://localhost:5173
```

- 前端热更新：改 `.vue`/`.ts` 秒级刷新
- API 自动代理：`vite.config.ts` 已配好 — `/api/m1/v1/*` → `localhost:18081`，`/api/d/identity/v1/*` → `localhost:18084`…
- 后端改完需重建对应服务镜像：`make build SVC=m1-seat && make up`

### 模式 3：纯本地（IDE 断点调试）

```bash
# 终端 1：只起数据库
make up-db     # 或 docker compose -f infra/compose/docker-compose.base.yml up postgres

# 终端 2：IDE 里直接 Run Application（Spring Boot）
# 或命令行：
./mvnw spring-boot:run -pl services/m1-seat

# 终端 3：前端 dev server
cd web && npm run dev
```

- 适合 **debug 后端业务代码**（断点、单步跟踪）
- 服务逐个启动，不用等 Docker 构建
- 需在 `application-local.yml` 里配本地数据库连接（默认已指向 `localhost:15432`）

| 模式 | 适用场景 | 前端热更新 | 后端断点 | 启动速度 |
|---|---|---|---|---|
| 1 全容器 | 验收、CI、演示 | ❌ | ❌ | 慢（首次） |
| 2 混合 | **日常开发** | ✅ | ❌（可 attach） | 中 |
| 3 纯本地 | 调试复杂逻辑 | ✅ | ✅ | 快 |

---

## ⚠️ 开工前必读（按顺序）

| 顺序 | 文档 | 为什么 |
|---|---|---|
| 1 | [`docs/11-六人分工与岗位职责.md`](docs/11-六人分工与岗位职责.md) | **先找到你是谁**：你负责哪个服务、哪些提交块、最容易踩什么坑 |
| 2 | [`docs/10-实施序列与提交剧本.md`](docs/10-实施序列与提交剧本.md) | **按块开工**：跨组关键路径、每个提交块的状态断言、驱动 AI 的指令模板 |
| 3 | [`AGENTS.md`](AGENTS.md) | **规则真源**：45 条硬规则。**每次动手前都要读** |
| 4 | [`docs/09-提交与版本管理规范.md`](docs/09-提交与版本管理规范.md) | 四段式提交、scope 约定、反模式 |
| 5 | [`docs/02-跨模块接口契约.md`](docs/02-跨模块接口契约.md) | 改接口前必看；`contracts/*.yaml` 是唯一真源 |

其余文档见 [`docs/README.md`](docs/README.md)。

---

## 目录结构

```
.
├── AGENTS.md                  ★ 规则真源（AI 与人共同遵守）
├── CODEOWNERS                   目录所有权（评审强制）
├── Makefile                   ★ 唯一操作入口，禁止绕过
├── pom.xml                      聚合父 POM（Maven 多模块）
├── contracts/                 ★ 接口契约唯一真源（OpenAPI 3.1，6 个服务各一份）
├── services/                    一个目录 = 一个可部署服务 = 一个数据库
│   ├── d-identity/              RBAC 身份权限与审计        owner: G2
│   ├── d-space/                 空间与座位主数据            owner: G1
│   ├── d-notify/                通知服务                    owner: G3
│   ├── m1-seat/                 自习座位预约                owner: G1
│   ├── m2-room/                 整教室预约与审批            owner: G2
│   └── m3-ticket/               物业报修工单                owner: G3
├── web/                         单一 Vue 3 + Vite 应用
│   └── src/{student,admin,shared,router}
├── infra/
│   ├── compose/                 docker-compose.{base,dev,test,prod}.yml
│   └── docker/                  service.Dockerfile / web.Dockerfile / postgres 初始化
├── .github/workflows/           CI/CD 流水线
├── scripts/                     检查脚本（提交规范 / 契约 / 跨库 / 伪测试 / 追踪矩阵）
├── tests/e2e/                   端到端集成测试（含 REQ-X-013 契约可用性冒烟）
└── docs/                        过程基线文档集（00 ~ 11）
```

---

## 三套环境（ADR-0007）

| 环境 | Compose project | 宿主机端口段 | 数据库后缀 | 谁能动 |
|---|---|---|---|---|
| dev | `csp-dev` | `1xxxx` | `_dev` | 任何组员 |
| test | `csp-test` | `2xxxx` | `_test` | 集成负责人（每周五 20:00–22:00 集成窗口） |
| prod | `csp-prod` | `3xxxx` | `_prod` | 发布负责人（人工审批后） |

```bash
make up                          # dev（默认）
make up ENV=test                 # test
make deploy-prod APPROVED=yes    # prod（需审批）
```

**四重隔离**：Compose project / 宿主机端口段 / 数据库后缀 / 数据卷名。三套环境**不共用任何数据库、数据卷或端口**（`AGENTS.md` R-35）。

**容器内统一使用 8080 端口**，宿主机端口由 compose 映射。

---

## 数据库

一个服务一个 database，**禁止跨库访问**（`AGENTS.md` R-05，CI 用 `make check-cross-db` 拦截）：

| 服务 | database |
|---|---|
| m1-seat | `db_m1_<env>` |
| m2-room | `db_m2_<env>` |
| m3-ticket | `db_m3_<env>` |
| d-identity | `db_d_identity_<env>` |
| d-space | `db_d_space_<env>` |
| d-notify | `db_d_notify_<env>` |

**Schema 由 Flyway 独占管理**：`spring.jpa.hibernate.ddl-auto=validate`，手工改库或改已合并的迁移脚本都会失败（R-01 / R-02）。

```bash
make reset          # 清库重建：空库 → 迁移 → 种子（验证 REQ-P-022）
make db-shell       # 进入 psql
```

---

## 提交前必须通过

```bash
make verify         # = test + ct + check + check-commits
```

CI 会在每次 push / PR 上跑同样的检查。硬门禁不通过 → PR 无法合并。

| 检查 | 内容 | 分级 |
|---|---|---|
| `C-01` | commitlint 格式 | 硬门禁 |
| `C-02` | 单次提交 ≤ 400 行有效变更 | 硬门禁 |
| `C-03` | 提交含 `Implements: REQ-XXX-nnn` | 硬门禁 |
| `C-04` | 无信息量 subject（`wip` / `update` / `fix: fix`） | 硬门禁 |
| `C-05` | 每周提交数 ≥ 3 | 警告（发布前 `STRICT=1` 变硬） |
| `C-06` | 最后 2 周提交占比 ≤ 30% | 警告 |
| `C-07` | 每条需求至少被 1 次提交提及 | 警告 |
| `C-08` | 单次提交不跨服务 scope | 硬门禁 |
| **`C-09`** | **`test` 提交的 diff 不含 `src/main/`（防事后拆分）** | **硬门禁** |

> **`C-09` 为什么重要**：AI 的常见作弊方式是"先写完所有代码，再用 `git add -p` 事后拆成四段式提交"。那样提交顺序看起来合规，但 `test` 提交之后测试就已经是绿的——"测试先行"的证据是假的。`C-09` 把这种违规变成机械可检。

---

## 一键运行单个服务（快速迭代）

不想每次都构建镜像时：

```bash
make up-min SVC=m1-seat,d-space      # 只起需要的容器
make run-svc SVC=m1-seat             # 在宿主机跑，支持 IDE 断点调试
```

---

## 遇到问题

| 现象 | 处理 |
|---|---|
| `make up` 起不来 | 先 `make doctor`；再 `make logs` 看具体服务 |
| 端口被占用 | `make doctor` 会列出占用者；或改 `infra/compose/.env.dev` |
| 数据库 schema 与实体不匹配 | 是**预期行为**（`ddl-auto=validate`）。写迁移脚本，不要改 `ddl-auto` |
| 健康检查一直 unhealthy | `make logs SVC=<服务名>`；确认 PostgreSQL 已 healthy |
| 提交被 `C-09` 拦下 | 说明 `test` 提交里混了实现代码。拆成 `test` + `feat` 两次提交 |

---

## 相关文档

- **过程基线**：[`docs/README.md`](docs/README.md)（索引与阅读顺序）
- **规则真源**：[`AGENTS.md`](AGENTS.md)
- **实施剧本**：[`docs/10-实施序列与提交剧本.md`](docs/10-实施序列与提交剧本.md)
- **分工到人**：[`docs/11-六人分工与岗位职责.md`](docs/11-六人分工与岗位职责.md)
