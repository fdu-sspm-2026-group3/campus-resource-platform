# M3 的 M1 地址配置修复交付（REQ-P-014）

代码候选 `06d3842bb2279a1f85daa37c3d8b9469a4b0fd94`；
契约 `4d298b5`、真实红测试 `6b11ad8`。
独立 worktree `/private/tmp/csp-m3-m1-endpoint`，
branch `feature/REQ-P-014-m3-m1-endpoint`，基于冻结
`485365273f0616932458e5fd884798ebb21f56da`。

冻结 v045 中 M3 application.yml 已读取 M1_BASE_URL，但 Compose 未注入，
云 cloud.env 白名单也未允许；因此受审地址无法到达真实 M3 容器。
本修复仅在 M3 environment 加入既有变量，并在云白名单加入结构化 URL 校验。
M2/M3 共享默认 `http://m1-seat:8080/api/m1/v1` 与显式覆盖值；未设置或空值
仍采用原默认。没有新增业务API、权限、服务行为、PIT或依赖。

云配置继续来自原受限文件：owner、父700、文件600/400及仓库外路径验证不变。
允许 HTTPS；HTTP 仅 localhost、IPv4/IPv6回环、m1-seat服务名或RFC1918 IPv4。
必须为 `/api/m1/v1`（可带一个末尾/）。拒绝公共HTTP、169.254元数据/链路本地、
0.0、userinfo、query/fragment（包括空分隔符）、非法端口、错误路径、
空白/控制字符/反斜线。错误只输出 `INVALID_CLOUD_M1_ENDPOINT`，不输出原值。
内网地址是否属于实际 csp-test bridge 仍由验收工具和操作者核对，不替代目标身份验证。

## 真实红绿证据

```bash
PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp \
DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock \
make test-cloud-m3-endpoint test-cloud-compose test-cloud-runtime \
  test-cloud-python-compat PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

- 红：Make endpoint 5个测试，26个子例失败、11个错误。真实 Compose M3默认与覆盖
  字段缺失；真实私有cloud.env→configuration被白名单拒绝。
  `/private/tmp/csp-m3-endpoint-red.log`。
- 绿：endpoint5、Compose4、runtime9、Python3.10语法/API3，共21项全部通过，
  `/private/tmp/csp-m3-endpoint-green.log`。真实 docker compose config 未启动容器。
- endpoint覆盖实际Compose默认/空值、HTTP服务/回环/bridge/HTTPS覆盖；实际700/600
  cloud.env读取、configuration→render；仅密钥目录依赖隔离，非模拟被测配置逻辑。
- 验证IPv6 `http://[::1]:28081/api/m1/v1` 接受，公共HTTP/userinfo/query/fragment/
  metadata/非法端口等拒绝；原后端回环绑定、资源限制、生产审批门禁仍绿。

新入口 `make test-cloud-m3-endpoint` 已加入原 `test-cloud` 汇总。
主Makefile已include cloud-tools.mk，无需重复 `-f scripts/cloud-tools.mk`，未修改Makefile。
未执行Java全量、PIT、真实云部署或故障恢复，不把配置绿测当业务验收完成。

## 主线程后续操作

主线程整合本分支提交后单独冻结 v046；不得移动或修改 v0.4.5-closeout-test。
自然11点M1窗口结束后，沿用原runner、同inode state锁、受审OCI/cache、私有env、
UID10001密钥及四watch登记，在新候选checkout执行原入口：

```bash
make cloud-deploy-test ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_STATE_DIR=/var/lib/csp \
  CLOUD_ENV_FILE=/var/lib/csp/test/cloud.env \
  CLOUD_TOKEN_ENV_FILE=/var/lib/csp/test/tokens.env \
  IDENTITY_KEY_DIRECTORY=/var/lib/csp/test/rsa \
  IDENTITY_RECEIPT_KEY_DIRECTORY=/var/lib/csp/test/receipts \
  CLOUD_OFFLINE_TEST=yes \
  CLOUD_OFFLINE_ENV_FILE=/var/lib/csp/test/base-images.env \
  CLOUD_WATCH_DEPLOY_FILE=/var/lib/csp/test/watch-deploy.json \
  CLOUD_BUILD_LOG_FILE='<runner拥有的700私有目录>/v046-build.log'
```

路径为既有配置示例，操作者保留实际受审值。正常地址采用服务名；故障验收才显式
切换到实际Docker bridge gateway。共享变量影响M2/M3，代理必须透传GET和所有
非本run M3精确key请求。部署和finally恢复均走同candidate/tag原Make构建，
不绕过cloud/watch锁、可信基础来源或版本门禁。
八healthy、六info同SHA及四watch各自ownTokensEqual需实际核验；
watch active/pending不等于应用完成。

仓库外 prepared 工具 `/private/tmp/csp-v045-m3-acceptance` 本轮保持原样。
其示例目前固定v045，主线程在新的私有run配置填入v046 SHA/tag/source及独立房间，
然后给明确串行信号；不以旧配置执行，不碰房间1/4或旧ticket。
本代理未执行云mutation、注册runner、GitHub设置或修改主worktree。
工具自动追加AGENTS.md审查段已删除，恢复与基线相同字节，未提交规则修改。
