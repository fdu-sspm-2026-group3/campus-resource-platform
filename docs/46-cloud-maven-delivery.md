# 云 test Maven 有限下载交付（REQ-P-014）

可合实现 `c7284b4`，契约 `973ab07`，配置/CI红测试 `ba03259`，
transport红测试 `965a7aa`，Linux transport执行适配 `6e90cfe`。
仅修改 infra 与云脚本；未修改业务、公共 Compose/cloud_config 字段、实际 workflow、
Makefile、密钥权限或生产发布门禁。主代理统一整合至下一候选版本再部署。

## 默认官方源重试

本轮无需 mirror 或 settings，默认保留 Maven 基础镜像官方源。
主代理报告：Central metadata HTTPS 200、约1.68秒，华为 Maven 探测失败且原因未细分；
不把华为标为可用源，不自动回退。单个metadata可达不证明全部artifact下载完成。

主代理在候选 checkout、runner 用户manager会话中，保留当前云配置、凭据、密钥、
受审 OCI 环境文件、私有构建日志、watch登记参数，调用：

```bash
make cloud-deploy-test ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_MAVEN_MIRROR_URL= CLOUD_MAVEN_TRUSTED_URLS= CLOUD_MAVEN_SETTINGS_FILE= \
  CLOUD_MAVEN_CONNECT_TIMEOUT_MS=10000 \
  CLOUD_MAVEN_READ_TIMEOUT_MS=30000 \
  CLOUD_MAVEN_PHASE_TIMEOUT_SECONDS=600
```

上例展示新增参数；既有部署参数必须继续传入或保留在当前环境。
独立分支尚未 include 时用 `make -f Makefile -f scripts/cloud-tools.mk`。
默认不需要 `cloud-maven-prepare`，不取消可信 OCI 检查，不碰签名/receipt目录。

dependency:go-offline 和 package 均通过同一封装执行：native transport、
连接10秒、socket读取30秒、HTTP retry一次、每个phase最多600秒；
范围与可配置键见 [契约](46-cloud-maven-contract.md)。phase时限是单次Maven调用，
两阶段分别计时，整个Compose仍沿用现有外层时限。读取超时不是全下载总时限。
保留失败，停止静默 `-q`，只输出phase开始/完成标记；详细错误仍进私有构建日志。
失败继续走原hook旧健康同SHA恢复，恢复 `apply=pending` 不代表已应用。

两阶段共享按来源隔离的 BuildKit `.m2/repository` cache，`sharing=locked`。
首次新增cache mount或切换来源可能重新下载，失败后的已完成缓存保留；
六服务同构建阶段可复用。运行镜像jar不充当依赖cache，不执行prune或no-cache。

## 可选受审 mirror

仅在操作者已明确选择并验证来源后使用。URL必须HTTPS且在精确URL信任清单内，
禁止凭据、query、fragment、变量替换。先准备当前runner拥有的仓库外test私有父目录700，
然后通过Make生成固定且无凭据的settings：

```bash
make cloud-maven-prepare ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_MAVEN_MIRROR_URL="$REVIEWED_MAVEN_URL" \
  CLOUD_MAVEN_TRUSTED_URLS="$REVIEWED_MAVEN_URL" \
  CLOUD_MAVEN_SETTINGS_FILE=/home/csp-runner/private/test/maven/settings.xml
```

路径仅是示例，必须对应已存在的私有父目录。重复执行验证相同内容，不覆盖不同XML。
部署时传同组三变量；settings只通过 `csp_maven_settings` BuildKit secret 挂载，
不写镜像ENV、不COPY进层、不接受任意 `<servers>`/proxy/profile 或额外Maven参数。
URL策略hash参与缓存键，来源隔离cache；settings内容不作为artifact可信证明。

独立 `infra/ci/cloud-deploy-test-step.yml` 已声明六个 `TEST_CLOUD_MAVEN_*`，
adapter清除宿主 `CLOUD_MAVEN_*` 后只映射这些显式TEST参数。
主代理按需接实际workflow；官方默认无需新增平台变量。
生产云入口拒绝非空 `CLOUD_MAVEN_*`，本轮不注册runner或修改GitHub设置。

## 红绿证据

- Make配置/CI 6项在实现前：3失败、2错误，缺策略/接线并继承旧prod settings路径。
  `/private/tmp/csp-cloud-maven-red.log`。
- transport在封装缺失时红；`/private/tmp/csp-cloud-maven-transport-red.log`。
- 实现后配置/Make/Compose6、原CI4、runtime8、watch hook5、Python3.10语法/API3，
  共26项全部绿，`/private/tmp/csp-cloud-maven-green.log`。
- 已有本地Linux镜像 `--pull=never`、只读Maven3.9.9目录，真实Maven连接受控HTTP服务，
  服务接受请求却不返回响应头：读取超时失败，测试3.116秒通过；
  `/private/tmp/csp-cloud-maven-transport-green.log`。
  测试HTTP只用于本地transport行为，云mirror配置仍拒绝HTTP。
- `javap`核验Resolver1.9.22：connectTimeout设置连接/连接池等待，
  requestTimeout设置socket读取；原默认requestTimeout为1800000ms（30分钟）。

```bash
make -f Makefile -f scripts/cloud-tools.mk \
  test-cloud-maven test-cloud-ci-offline test-cloud-runtime \
  test-cloud-watch-deploy test-cloud-python-compat \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python

make -f Makefile -f scripts/cloud-tools.mk test-cloud-maven-transport \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  CLOUD_MAVEN_TEST_HOME=/Users/bytedance/.m2/wrapper/dists/apache-maven-3.9.9/3477a4f1 \
  CLOUD_MAVEN_TEST_IMAGE=csp-key-probe-validation:test
```

Compose secret模型通过真实Compose解析；尚未执行本轮完整应用BuildKit构建或ECS部署，
不声称已证明镜像层无secret、cache实际命中或全部artifact可达。固定settings无凭据，
实际构建与运行提交由主代理在统一候选验证。未重复UCG，AGENTS.md未修改。

## runner既有官方归档复用

现有 `cloud-runner-probe` 已接受私有目录内严格版本文件名的缓存归档。
主代理将本机已验证的官方文件SSH转运到当前runner拥有的700目录，保持原版本与独立SHA；
无需新下载，调用：

```bash
make cloud-runner-probe PYTHON=python3 \
  CLOUD_RUNNER_DIR=/home/csp-runner/private/runner \
  CLOUD_RUNNER_VERSION="$VERIFIED_RUNNER_VERSION" \
  CLOUD_RUNNER_SHA256="$VERIFIED_RUNNER_SHA256"
```

目录内文件名必须为 `actions-runner-linux-x64-<版本>.tar.gz`。
probe先核SHA，再受限解包并核ELF x86_64，临时解包删除，不安装/注册；
不使用 `cloud-runner-download`，该目标要求空目录且重新下载。
缓存不存在会走原官方有界下载；缓存SHA错误拒绝，不用替代源。
GitHub注册token仍缺，本轮仅交付准备能力。
