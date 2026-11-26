# 云端服务器与流水线交付

本轮基于 `d9d7abd`，候选分支 `feature/REQ-P-014-cloud-pipeline`，工作区
`/private/tmp/csp-closeout-infra`。没有推送、远端安装、runner 注册、GitHub 设置
修改或实际部署。用户及主代理执行的 ECS 操作单独记录，不能计入本代理实测。

## 已交付代码

| 文件 | 用途 |
|---|---|
| `scripts/cloud-bootstrap.sh` | Ubuntu 22.04 amd64 容量检查、Docker 签名源安装及真实 Compose 标签探测 |
| `scripts/cloud-source-probe.sh` | HTTPS 下载公钥、验证 InRelease 签名和 amd64 包索引 SHA256 |
| `scripts/cloud-images.py` | 显式可信 registry + 完整 digest 拉取，检查 RepoDigests、Linux/amd64 和镜像 ID |
| `scripts/cloud_config.py` | 仓库外秘密、环境字段边界、可信镜像、固定云合成配置 |
| `scripts/cloud-runtime.py` | 主机预检、跨 checkout 部署锁、test 实际 Git 元数据及版本检查 |
| `scripts/cloud-production.py` | 云生产渲染适配，复用原生产执行入口及来源门禁 |
| `scripts/cloud-runner.py` | 指定版本/checksum 下载、显式注册和 systemd 服务操作 |
| `scripts/cloud-tools.mk` | 全部云操作及测试的 Make 入口 |
| `infra/compose/docker-compose.cloud-{test,prod}.yml` | 以 `!override` 替换端口，后端与 PG 仅 IPv4 回环 |
| `infra/compose/docker-compose.cloud.yml` | 内存、CPU、PID、日志轮转 |
| `infra/compose/docker-compose.base.yml` | PG 与构建基础镜像来源参数 |
| `infra/compose/.env.cloud.example` | 仓库外每环境配置模板，Web 空绑定默认回环 |
| `infra/docker/{service,web}.Dockerfile` | 依赖下载失败终止、Java 固定非 root UID 10001 |
| `.github/workflows/ci.yml` | 静态云回归、显式 runner 就绪、独立秘密路径及不取消部署 |
| `infra/tests/test_cloud_*.py` | Compose、秘密、实际进程锁、工作流、生产适配及镜像探测回归 |

test/prod 各八容器，内存上限每环境 3840 MiB，两套合计 7.5 GiB。
CPU 配额为每 JVM 0.75、PG 1、Web 0.25；这是各容器上限，部署由一把跨环境锁串行。
日志每容器最多 30 MiB，两环境约 480 MiB，不包含 Docker 构建缓存与数据卷。
Dockerfile 构建阶段不受运行内存限制，因此设置 `COMPOSE_PARALLEL_LIMIT=1`。

## 主代理操作入口

主代理已在集成分支 include `scripts/cloud-tools.mk`，并将 `test-cloud` 接入 `check`。
本独立分支不修改 Makefile，尚未 include 时为每条命令增加
`-f Makefile -f scripts/cloud-tools.mk`。

```bash
make cloud-bootstrap CLOUD_APT_SOURCE=huawei
make cloud-source-probe CLOUD_APT_SOURCE=huawei
make test-cloud
```

bootstrap 默认源为官方 `download.docker.com`；`huawei` 显式选择
`repo.huaweicloud.com/docker-ce/linux/ubuntu`。不自动回退、替换 daemon.json、
调整防火墙、增加 docker 组成员或注册 runner。

镜像探测需使用主代理已经核验来源的完整 digest，工具不推导可信来源：

```bash
make cloud-image-probe \
  CLOUD_TRUSTED_REGISTRIES='<可信registry主机名，多个以逗号分隔>' \
  CLOUD_PROBE_IMAGE='<完整registry/repository>@sha256:<已核验的64位digest>'
```

Docker Hub 显式引用为 `docker.io/library/...@sha256:...`，allowlist 为 `docker.io`。
私有 registry 使用 Docker 当前已配置的认证，凭据不得写入命令或仓库。
拉取失败返回 `CLOUD_IMAGE_PULL_FAILED`，不继续 inspect 或回退加速器。

以下目录和文件由主代理在仓库外预置，准备完成后运行预检与部署：

- `CLOUD_STATE_DIR`：当前部署用户拥有的 0700 目录，默认 `/var/lib/csp`；
  `deploy.lock` 由工具创建为 0600，不删除锁文件。
- `CLOUD_ENV_FILE` 与 `CLOUD_TOKEN_ENV_FILE`：当前用户拥有的 0600/0400 普通文件，
  父目录 0700，路径必须包含独立 `test` 或 `prod` 段，不接受符号链接或 checkout。
- PG 密码至少 24 字符；镜像配置必须包含完整 registry 前缀及非 latest tag 或 digest，
  来源必须列在 `CLOUD_TRUSTED_REGISTRIES` 中。
- RSA `signing.jwk` 和回执 `mac.key`：独立 0700 目录、0600/0400 文件，owner UID 10001，
  与 Java 镜像的 `csp` 用户匹配。test/prod 各自独立，不能与令牌文件共享目录。
  秘密的实际格式仍由身份服务加载器验证，不自动替换无效秘密。

```bash
make cloud-doctor ENV=test CLOUD=1 \
  CLOUD_ENV_FILE='<私有test/cloud.env>' \
  CLOUD_TOKEN_ENV_FILE='<私有test/tokens.env>' \
  IDENTITY_KEY_DIRECTORY='<私有test/rsa>' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<私有test/receipts>'

make cloud-deploy-test CLOUD=1 \
  CLOUD_ENV_FILE='<私有test/cloud.env>' \
  CLOUD_TOKEN_ENV_FILE='<私有test/tokens.env>' \
  IDENTITY_KEY_DIRECTORY='<私有test/rsa>' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<私有test/receipts>'

make cloud-deploy-prod CLOUD=1 APPROVED=yes VERSION=vX.Y.Z \
  RELEASE_RUN_ID='<已发布清单的CI run ID>' \
  CLOUD_ENV_FILE='<私有prod/cloud.env>' \
  CLOUD_TOKEN_ENV_FILE='<私有prod/tokens.env>' \
  IDENTITY_KEY_DIRECTORY='<私有prod/rsa>' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<私有prod/receipts>'

make cloud-rollback CLOUD=1 APPROVED=yes VERSION=vX.Y.Z \
  CLOUD_ENV_FILE='<私有prod/cloud.env>' \
  CLOUD_TOKEN_ENV_FILE='<私有prod/tokens.env>' \
  IDENTITY_KEY_DIRECTORY='<私有prod/rsa>' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<私有prod/receipts>'
```

生产还需可访问 GitHub API 的平台凭据、受信 operator checkout、main 可信 tag、
成功质量门禁/镜像发布清单及七个有效 GHCR digest/OCI 标签。GitHub Actions 下
原执行器还会读取 production Environment 并确认 required reviewers 已配置。
`APPROVED=yes` 只表示当前操作授权，不能代替这些来源证明和平台审批配置。

runner 目录须由独立非 root 用户拥有，已有 Docker daemon 访问权限由主代理管理。
runner 版本及 SHA256 从 GitHub 官方 release 取得后执行以下独立目标：

```bash
make cloud-runner-download CLOUD_RUNNER_DIR='<已准备的空目录>' \
  CLOUD_RUNNER_VERSION='<官方版本>' CLOUD_RUNNER_SHA256='<独立核验SHA256>'
make cloud-runner-register CLOUD_RUNNER_DIR='<runner目录>' \
  CLOUD_RUNNER_URL='https://github.com/fdu-sspm-2026-group3/campus-resource-platform' \
  CLOUD_RUNNER_NAME='<runner名称>' CLOUD_RUNNER_TOKEN_FILE='<受限注册令牌文件>'
make cloud-runner-service CLOUD_RUNNER_DIR='<runner目录>' CLOUD_RUNNER_USER='<非root用户名>'
```

工作流启用前需配置 `CLOUD_RUNNER_READY=true`，专属 runner 标签 `csp-cloud`，
`CLOUD_STATE_DIR`，两环境各自 `*_CLOUD_ENV_FILE`、`*_CLOUD_TOKEN_ENV_FILE`、
`*_IDENTITY_KEY_DIRECTORY` 和 `*_IDENTITY_RECEIPT_KEY_DIRECTORY`。
Environment reviewers、分支保护及安全组不是上述代码创建的。

## 红绿及现场证据

| 提交/日志 | 实际结果 |
|---|---|
| `a406721` | 云契约与预先提交计划；基线完整 `make verify` 通过 |
| `f62cebd` | 12 项云回归全部红，因覆盖/实现缺失及旧 runner 配置失败，0 跳过 |
| `d2c7d9c`、`f1c04e4`、`48aaa6d` | 独立修正内存 JSON 类型、脚本模块路径和独立 Make 参数匹配 |
| `7722ff1` | 4 项 Compose 红回归转绿，原 9 项隔离回归通过 |
| `8bbeed3` | bootstrap/runner 3 项回归转绿 |
| `0a1c9dc` | 文件权限、显式源信任及实际竞争进程锁 4 项转绿 |
| `fe4e3dc` | 云工作流 1 项和原生产回归 43 项通过；提交正文“63”以此纠正 |
| `0625e34` → `8abd543` | 云生产适配先红后绿，3 项真实 Compose 检查通过 |
| `a05b7b3` → `5d60850` | 实际分支元数据新增回归先红，修复后运行回归 5 项通过 |
| `3f47732` | repo/mirrors 两华为源均通过公钥指纹、InRelease 签名及索引 SHA256/五个包检查 |
| `9923ea6` → `23daeff` | 镜像探测 3 项先红后绿，包括 pull 失败停止、digest 和平台不符拒绝 |
| `9944d50` → `9677f43` | 配置边界先红后绿，运行回归 7 项通过 |

原始日志在本机 `/private/tmp/csp-infra-*.log`；包括 baseline-verify、cloud-red、
compose-green、bootstrap-green、runtime-green、workflow-green、production-red/green、
branch-red/green、huawei-source-probe、huawei-mirrors-probe、images-red/green、
config-red/green、final-check 和 final-verify。日志没有真实部署秘密。

最终专项 Make 检查通过：云回归 21 项、原 Compose 隔离 9 项、原生产回归 43 项，
提交规范六项硬门禁通过。所有测试都通过 Make 执行，正常 commit hooks 未绕过。
最终完整 `make verify` 通过：729 项 Java 测试，0 Failure、0 Error、0 Skip，
以及契约、静态、身份、生产、网页与提交门禁。

用户报告 ECS 使用固定 `8bbeed3` 执行 bootstrap 成功：Docker 29.8.2、
Compose 5.5.1，`!reset` probe 通过；这是主代理/用户现场证据。
主代理已取得官方 PostgreSQL amd64 digest，ECS 实际拉取返回
`CLOUD_IMAGE_PULL_FAILED`，未回退镜像加速器。追加 test 专用 OCI 离线转运任务，
本轮文档提交后按独立契约、红回归、实现顺序推进。

## 尚未完成与限制

- 本代理未执行任何远端安装、部署或 runner 注册。当前 GH CLI 无登录态，
  Git SSH fetch 不表示具备 runner/Environment API 权限。
- 公网安全组未知，默认 Web 回环；公网/TLS/域名需主代理确认并实施。
- 新镜像的实际 pull 与整栈云部署仍待主代理，代码回归不代表生产发布完成。
- 当前秘密变量列表含 M1/M3 通知及 M2 服务凭据；后续 D_NOTIFY_M2_TOKEN、
  M2/M3 审计等必须按各业务线实际参数追加 Compose 与允许列表，不臆造名称。
- `docker save/load` 的归档 SHA256、镜像 ID/架构可以证明传输一致性，
  不能据此创造缺失 RepoDigests。离线候选只用于授权 test，尚未增加传输工具；
  生产继续要求已验证的 registry digest。
- UCG Quick 已执行，返回该脚本/工作流范围不适用、无 Findings/Manifest；
  不将此结果表述为代码审查通过。mentor 自动追加的 AGENTS.md 已恢复，没有提交。
