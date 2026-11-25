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

## 🪟 Windows 组员必读（高频踩坑）

本仓库的构建脚本是 shell 脚本 + Makefile，**原生 Windows 的 cmd / PowerShell 无法直接运行**。按下面的方式配置。

### 1. 必须用 WSL2（强烈推荐）或 Git Bash

| 方案 | 可行性 | 说明 |
|---|---|---|
| **WSL2 + Ubuntu** | ✅ **推荐** | 与 CI 的 Linux runner 一致，Docker Desktop 原生集成 |
| Git Bash | ⚠️ 可用但受限 | `make` 需额外安装；Docker 路径易出问题 |
| cmd / PowerShell | ❌ 不可用 | 没有 `make`、`bash`、`chmod` |

**WSL2 首次环境准备**（一次性，约 3 分钟）：

```bash
# 在 WSL2 的 Ubuntu 终端里执行
sudo apt update
sudo apt install -y make git curl unzip

# JDK 17（Maven 由 ./mvnw 自动下载，不需要单独装）
sudo apt install -y openjdk-17-jdk
java -version   # 应显示 17.x

# 验证
make --version
```

Node.js 只在需要跑前端 dev server 时安装（模式 2/3）：
```bash
curl -fsSL https://deb.nodesource.com/setup_20.x | sudo -E bash -
sudo apt install -y nodejs
```

### 2. 仓库必须放在 WSL2 的 Linux 文件系统里

```bash
# ✅ 正确
cd ~ && git clone <repo-url>

# ❌ 错误（跨文件系统，性能差且执行位丢失）
cd /mnt/c/Users/<你>/... && git clone <repo-url>
```

**原因**：放在 `/mnt/c/` 下，Linux 的执行位（`+x`）无法保存，`./mvnw` 会报 `Permission denied`。

### 3. clone 前先关闭 autocrlf

```bash
# 在 WSL2 / Git Bash 里执行一次即可（全局设置）
git config --global core.autocrlf input
```

> 本仓库已有 `.gitattributes` 强制 `*.sh` / `mvnw` 用 LF，**优先级高于 autocrlf**。
> 但设成 `input` 可以避免其他文件被误转，双保险。

### 4. 已经 clone 坏了？用这三行修复

如果你已经遇到 `/bin/bash^M: bad interpreter`，说明工作区文件被转成了 CRLF。执行：

```bash
cd <仓库目录>

# 1. 关闭自动转换
git config core.autocrlf input

# 2. 清空索引并重新检出（按 .gitattributes 规则重写工作区文件）
git rm --cached -r . --quiet
git reset --hard

# 3. 验证：应该输出 "LF"，不含 "CRLF"
file mvnw
```

预期输出：
```
mvnw: POSIX shell script, ASCII text executable
```

如果仍显示 `with CRLF line terminators`，说明 `.gitattributes` 没生效——先 `git pull` 拉取最新的 `.gitattributes` 再重复步骤 2。

### 5. Docker 与 WSL2 集成

Docker Desktop → Settings → Resources → WSL Integration → 勾选你用的发行版（如 Ubuntu）。

验证：
```bash
docker run --rm hello-world
```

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
| **`/bin/bash^M: bad interpreter`** | **Windows 换行符问题**。见上文「Windows 组员必读」第 4 节，三行命令修复 |
| **`./mvnw: Permission denied`** | 执行位丢失。`chmod +x mvnw scripts/*.sh tests/e2e/*.sh`；若在 `/mnt/c/` 下，把仓库移到 WSL2 的 `~/` |
| **`make: command not found`** | WSL2 里 `sudo apt install make`；原生 Windows 无 make |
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

### P4生产镜像门禁

生产应用只使用已通过质量门禁的main标签CI镜像；不会本地构建。
发布、重启、回滚、迁移及生产凭据重建统一核验版本、CI清单、镜像digest和最终Compose模型，
操作须明确APPROVED=yes及VERSION。推荐同时指定RELEASE_RUN_ID固定目标CI归档。
身份RSA与回执秘密需预置独立只读目录。当前production审批规则与runner尚未配置，
CI会拒绝缺审批人的生产启动；本批不代表生产已部署。
完整入口、测试证据及发布主责事项见[生产镜像门禁交付](docs/37-P4生产镜像来源交付与验收.md)。
宿主机run-svc仅支持dev/test；make deploy-test及rollback按目标环境选择默认文件，显式覆盖保留。
