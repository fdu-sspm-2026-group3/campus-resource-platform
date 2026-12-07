# GitHub 管理落地：三项外部操作（REQ-P-013/014/015）

2026-12-07，按 ADR-0028，测试部署在 `main` 的 push 通过质量门禁后运行。
GitHub 已确认 `CODEOWNERS` 列出的四位成员均具有写权限。现有分支保护和
Rulesets 在当前私有组织套餐下未执行。

- ECS 上的 `csp-cloud-test` 已注册并在线。专用
  [Runner Group](https://github.com/organizations/fdu-sspm-2026-group3/settings/actions/runner-groups/3)
  仅允许本仓库 `.github/workflows/ci.yml@refs/heads/main` 使用。
- GitHub `test` 环境仅允许 `main`，测试路径与离线镜像变量已核验，ECS
  测试部署预检通过，仓库变量 `CLOUD_RUNNER_READY` 已启用。
- [PR #84 合入后的第二次 CI](https://github.com/fdu-sspm-2026-group3/campus-resource-platform/actions/runs/47803461613/attempts/2)
  通过质量门禁，测试部署作业仍显示跳过。自动部署验收需要一次新的 `main`
  push，核对部署作业由 `csp-cloud-test` 执行、八个核心容器健康、六个服务
  报告这次 push 的完整提交号。
- `production` 审批、正式生产发布和回退演练仍待完成。

以下各节保留此前的配置过程和历史记录。

本轮交付清单与 GET 核验入口，并已在 ECS 完成 runner 正式安装。
gh 未登录、runner 未注册；test/production Environment 与 main/develop
分支保护尚未通过管理员认证核验，保留待办，不能从未认证的结果推断实际配置。
云 v0.4.5 测试部署由 Make 完成，不作为 GitHub CI 已执行的证据。
docs63 留给 writer；本线仅使用 [docs64 契约](64-github-readiness-contract.md) 与本文。

## 1 管理员落实分支保护与真实 owner

对 `main`、`develop` 启用 PR 必经、至少一位非作者 approve、CODEOWNERS review、
新提交撤销旧 approval、最近一次 push 必须由其他人批准；无 PR bypass allowance，
规则适用于管理员，禁止 force push 与删除分支，合并前要求分支最新。
required check 选择实际 GitHub Actions 来源的 **`质量门禁`**；
该聚合 job 检查 build、contract、static、commit，不能用其中某个绿 job 替代。

通过 PR 将 CODEOWNERS 的 `@csp/*` 占位映射为真实且有写权限的用户/团队，
覆盖各服务、公共层、契约与基础设施；不能把删除占位等同于 owner 生效。
当前已填一位实际 M3 owner，其余占位仍是待办。同一作者不能批准自己的 PR。
仅有 rulesets 时需人工查看有效规则；工具不把 classic protection 的 404
推断为保护存在，也不自动重建规则。若产品配额不支持，继续登记未完成。

## 2 管理员落实生产审批，保留 test 自动部署

建立 `test` Environment，不设置 required reviewers。`develop` 的受保护 push
经 `质量门禁` 后运行 `cloud-deploy-test-ci ENV=test CLOUD=1`；PR 验证用 hosted runner。
建立 `production` Environment，设置有效 required reviewers、禁止 self-review、
禁止管理员绕过；Deployment branches and tags 仅登记 **Tag 类型 `v*`**，不放行 branch。
reviewer 应与发起生产部署者不同，并具有仓库所需访问权限。

生产仍需质量门禁、publish-images、来自 main 的提交、严格 `vMAJOR.MINOR.PATCH`
及经过 CI manifest 验证的 GHCR digest；`v0.4.3-closeout-test` 不满足生产版本门禁。
`APPROVED=yes` 是 Make 调用参数，不能替代 Environment 审批；test 离线 OCI、
本地包/cache 转运不能成为生产来源。产品/组织不支持 required reviewers 时，
生产继续阻断，不能以提前点确认或文档签字伪装平台审批。

## 3 管理员注册 runner、填路径变量，再核验一次真实 CI

官方 2.338.2 已通过 Make 在 `csp-runner` 用户下正式安装，
9394 个归档文件与安装内容逐件相等，安装目录为
`/home/csp-runner/private/runner-installed`。该实例没有 `.runner` 或
`.credentials`，注册与上线仍未完成。
下列 import 命令保留供全新服务器使用，不在当前已安装目录重跑。
目标及直接父目录须为当前用户的 700 目录，目标必须空，归档 600/400。

```bash
make -f Makefile -f scripts/cloud-tools.mk cloud-runner-import PYTHON=python3 \
  CLOUD_RUNNER_ARCHIVE=/home/csp-runner/private/runner/actions-runner-linux-x64-2.338.2.tar.gz \
  CLOUD_RUNNER_DIR=/home/csp-runner/private/runner-installed \
  CLOUD_RUNNER_VERSION=2.338.2 \
  CLOUD_RUNNER_SHA256=baebf204307bac6193480852732f0aba2ae97b6c5597c244f4d5558390147c40
```

管理员从仓库 Settings → Actions → Runners 获取一小时 registration token，
放入 runner 私有文件；管理 PAT 保留在管理者工作站，二者不能混用。
不把 token 写进命令参数、仓库、日志或聊天。注册与启动由后续操作者执行：

```bash
make -f Makefile -f scripts/cloud-tools.mk cloud-runner-register PYTHON=python3 \
  CLOUD_RUNNER_DIR=/home/csp-runner/private/runner-installed \
  CLOUD_RUNNER_URL=https://github.com/fdu-sspm-2026-group3/campus-resource-platform \
  CLOUD_RUNNER_NAME=csp-cloud-test \
  CLOUD_RUNNER_TOKEN_FILE=/home/csp-runner/private/github/runner-registration.token
make -f Makefile -f scripts/cloud-tools.mk cloud-runner-service PYTHON=python3 \
  CLOUD_RUNNER_DIR=/home/csp-runner/private/runner-installed \
  CLOUD_RUNNER_USER=csp-runner
```

service 入口需要 OS 管理员批准既定 svc.sh install/start；不授予 sudo ALL。
runner 为非 root、标签 `self-hosted/Linux/X64/csp-cloud`；Docker 组具有 root 等效能力，
必须控制能修改/触发其 workflow 的代码来源。watch 使用同一用户 manager 与 state 锁。

GitHub Variables 存路径/非秘密配置，业务 token 仍保留 ECS 私有文件：

| 位置 | 设置 |
| --- | --- |
| Repository Variables | `CLOUD_RUNNER_READY=true`，仅 runner online 且路径核验后启用；Environment 同名值无法启用 job 条件 |
| Repository 或各 Environment | `CLOUD_STATE_DIR`，沿用已迁给 runner 的同 inode state/锁 |
| test | `TEST_CLOUD_ENV_FILE`、`TEST_CLOUD_TOKEN_ENV_FILE`、`TEST_IDENTITY_KEY_DIRECTORY`、`TEST_IDENTITY_RECEIPT_KEY_DIRECTORY`、`TEST_CLOUD_WATCH_DEPLOY_FILE` |
| test 当前离线来源 | `TEST_CLOUD_OFFLINE_ENABLED=true`、`TEST_CLOUD_OFFLINE_ENV_FILE` 指向 runner 可访问且已核验的实际 proof/layout；不能仅填另一个副本 |
| test 按需 | `TEST_CLOUD_KEY_PROBE_IMAGE`、`TEST_CLOUD_BUILD_LOG_FILE`；Maven 六项 `TEST_CLOUD_MAVEN_{MIRROR_URL,TRUSTED_URLS,SETTINGS_FILE,CONNECT_TIMEOUT_MS,READ_TIMEOUT_MS,PHASE_TIMEOUT_SECONDS}` |
| production | `PROD_CLOUD_ENV_FILE`、`PROD_CLOUD_TOKEN_ENV_FILE`、`PROD_IDENTITY_KEY_DIRECTORY`、`PROD_IDENTITY_RECEIPT_KEY_DIRECTORY`；禁止 TEST 离线变量接入 |

路径须由操作者核对现有文件与 owner；RSA/receipt 保持 UID10001 的 700/600，
runner 通过只读容器 probe 验证，不能递归 chown 或扩大私钥权限。
Maven 默认官方 Central 与有限超时；设置 mirror 时 URL、trusted URLs、settings 文件
三项必须同时受审，不能假定某公共镜像可达。四 watch 登记必须引用已安装配置，
CI hook 的 restart/pending 不等于应用完成；按各服务 ENV_NAMES 核验 ownTokensEqual，
并核验八容器健康、六服务完整新 SHA。首次真实 develop CI 后保存 run URL 和上述结果。

## 凭据最低权限与只读 Make 核验

fine-grained PAT 仅选本仓库；账号本身仍需仓库 admin，必要时完成组织批准/SSO。

| 用途 | Repository permissions |
| --- | --- |
| 本只读核验 | Metadata/read（自动）、Administration/read、Actions/read、Contents/read、Variables/read、Environments/read |
| 一次管理落地 | Administration/write、Variables/write，保留 Actions/read、Contents/read、Environments/read；写环境 Variables 时另需 Environments/write |
| 修改 CODEOWNERS/分支代码 | 才需 Contents/write，仍走 PR；修改 workflow 另按 GitHub 要求授予 Workflows/write |

不需 admin:org、packages/write，也不把管理 PAT 长期放在 runner。
管理文件示例为工作站仓库外 `$HOME/.csp-admin/github-management.token`；
注册文件为上文 ECS `/home/csp-runner/private/github/runner-registration.token`。
两者均由消费用户拥有，直接父目录 700、文件 600/400、无符号链接/硬链接。

```bash
make -f Makefile -f scripts/cloud-tools.mk cloud-repo-readiness PYTHON=python3 \
  CLOUD_REPO_TOKEN_FILE="$HOME/.csp-admin/github-management.token"
make -f Makefile -f scripts/cloud-tools.mk \
  test-cloud-repo-readiness test-cloud-python-compat PYTHON=python3
```

入口也接受 `GH_TOKEN`，其优先于文件；不读取 gh 登录缓存，不回显 token/变量值。
无凭据实跑为 `GITHUB_AUTH_REQUIRED`、`repoReady=false`、非零退出。
认证后的真实 GitHub GET 尚未执行；401/403/404/网络/截断均保留 unknown，
不把隐藏资源当已配置。JSON ready 仅表示列出的管理字段通过，
owner 身份、有效 rulesets、源码门禁和真实 CI/生产结果仍需人工审阅。

本轮红：入口缺失 5 errors，仓库开关/错误响应失败 2，官方分页失败 4；
最终 Make HTTP/文件/分页 8 + Python3.10 语法/API 3 全绿。
日志 `/private/tmp/csp-repo-readiness-final-green.log`；未重复 UCG，未修改 AGENTS.md。
原 docs20/23 保留历史记录；当前命令与边界引用
[流水线](46-cloud-pipeline-delivery.md)、[非root与CI](46-cloud-nonroot-ci-delivery.md)、
[runner归档](46-cloud-runner-archive-delivery.md)、[watch hook](46-cloud-watch-deploy-delivery.md)。
官方权限与分页依据：[Variables](https://docs.github.com/en/rest/actions/variables)、
[Runners](https://docs.github.com/en/rest/actions/self-hosted-runners)、
[Environments](https://docs.github.com/en/rest/deployments/environments)。
