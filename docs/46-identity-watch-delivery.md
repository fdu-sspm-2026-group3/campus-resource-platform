# 身份凭据续期与非root watch交付（REQ-P-014）

字段实现 `f03f282` 对齐 credentials/apply/secret allowlist：
M1 全部三用途 `D_IDENTITY_AUDIT_TOKEN`、`M1_CHECKIN_CONFIG_TOKEN`、
`D_NOTIFY_M1_TOKEN`；M3 全部三用途 `M3_SERVICE_TOKEN`、
`D_NOTIFY_M3_TOKEN`、`M3_IDENTITY_SERVICE_TOKEN`。续期一次登录后原子替换该服务
全部env槽，撤销清空全部槽并保留其他服务。apply拒绝缺失或不一致的用途，移除
进程中旧token。没有修改主代理的Compose、cloudconfig业务字段或Java代码。

watch实现 `587e513`；单元准备与安装分别通过Make。已有发行/导入的服务凭据与
watch配置由主代理在仓库外预置；所有文件当前用户拥有，父目录0700、文件0600。
路径含相应dev/test/prod段，不接受符号链接、checkout或配置/输出碰撞。
watch只读取服务凭据，不需要管理员密码。稳定checkout路径用于ExecStart。

配置例子仅含环境、服务和文件路径：

```json
{
  "environment": "test",
  "service": "m1-seat",
  "credentials_file": "/home/csp-ops/private/test/m1/credentials.json",
  "token_file": "/home/csp-ops/private/test/m1/token.json",
  "token_env_file": "/home/csp-ops/private/test/tokens.env",
  "apply": false,
  "cycles": 0
}
```

URL默认按环境选择localhost身份端口；可显式提供`base_url`，远程仅接受HTTPS，
不接受内嵌用户名、密码、query等。`cycles=0`持续运行；有界cycles用于测试。
每个服务独立配置；同环境可以共享0700目录内token overlay，原子文件锁保留其他
服务值；dev/test/prod不得共享凭据或输出文件。

主代理在非root操作用户下执行准备，审阅生成unit后显式安装：

```bash
make cloud-identity-watch-prepare PYTHON=python3 \
  IDENTITY_WATCH_PYTHON=/usr/bin/python3 \
  IDENTITY_WATCH_CONFIG_FILE=/home/csp-ops/private/test/m1/watch.json \
  IDENTITY_WATCH_UNIT_DIR=/home/csp-ops/private/units

make cloud-identity-watch-install PYTHON=python3 \
  IDENTITY_WATCH_PYTHON=/usr/bin/python3 \
  IDENTITY_WATCH_CONFIG_FILE=/home/csp-ops/private/test/m1/watch.json \
  IDENTITY_WATCH_UNIT_FILE=/home/csp-ops/private/units/csp-identity-watch-test-m1-seat.service
```

本独立分支尚未include时，每条make增加`-f Makefile -f scripts/cloud-tools.mk`。
安装只操作当前用户`~/.config/systemd/user`，daemon-reload、enable --now；
拒绝root、非Linux、被改写或非同名unit，不配置sudo、Docker组或linger。
主代理需提供可用用户manager；开机和退出会话后常驻所需linger由主代理确认。
unit含UMask0077、NoNewPrivileges、禁core与失败重启，不含token或Environment值。

`apply=false`只续期文件，既有容器环境不会自动改变。dev/test可显式`apply=true`，
同时提供完整`compose_files`（绝对路径-f列表）和私有`env_file`；必须与正在运行
的stack一致，所需Compose变量要在该env文件可解析。生产autoapply拒绝。
生产文件刷新后按既有main/tag/CI/digest门禁人工批准`identity-apply-token`，如：

```bash
make identity-apply-token ENV=prod APPROVED=yes VERSION=vX.Y.Z \
  RELEASE_RUN_ID='<成功发布run ID>' \
  IDENTITY_SERVICE=m1-seat IDENTITY_TOKEN_ENV_FILE='<私有prod/tokens.env>' \
  ENV_FILE='<私有prod/cloud.env>' COMPOSE_FILES='<已审阅生产-f列表>'
```

红证据：`2df5e51`在真实HTTP/实际apply上3测试5处失败；
`c660b37`的watch3项全红；`f4b609c`补输出碰撞与unit名称红回归。
绿证据：云专项43项、原身份工具32项、生产门禁43项通过。真实Ubuntu22.04容器
非root用户Python3.10.12的兼容3项和watch5项通过。systemd249 user unit
语法verify退出0，临时容器无系统bus会产生该条件提示；未安装/启动user service。
日志在`/private/tmp/csp-infra-watch-{all-green,production-green}.log`和
`/private/tmp/csp-infra-watch-python310-systemd-green.log`。

完整make verify在Java真实HTTP回归失败于范围外
`IdentityCredentialToolHttpTest.java:88`旧两槽撤销预期，owner需将期望改为
`D_IDENTITY_AUDIT_TOKEN=\nD_NOTIFY_M1_TOKEN=\nM1_CHECKIN_CONFIG_TOKEN=\n`。
没有弱化断言或跳过测试。记录在`/private/tmp/csp-infra-watch-verify.log`。
用户要求不重复UCG，沿用先前检查；AGENTS.md保持未修改。

主代理选择专属`csp-runner`时，watch配置、凭据与输出目录可迁为该用户700/600；
不需要停止root SSH。用户manager运行于该用户，root执行安装会被拒绝。
仅续期文件不需要Docker组；自动apply与GitHub runner执行Docker才需要已授权访问。
加入Docker组具有宿主机root等效能力，不能作为密钥文件跨owner访问方案。
当前cloud_config直接stat UID10001的700目录内密钥，非root部署用户无法遍历；
迁移cloud配置owner前需要主代理补元数据核验路径，保留秘密文件600/400与10001
独立owner。先安装apply=false watch不受此限制；不要放宽RSA/receipt权限绕过。

当前apply参数是`--no-build --no-deps --force-recreate`，没有`--build`，
因此不执行离线FROM构建；它仍读取当前checkout的Compose，且没有共享cloud部署锁
或固定运行镜像与提交。现阶段四个watch保持apply=false；文件续期成功不代表
运行容器已获取新token。主代理使用当前运行版本串行应用后检查健康与提交。
不要四个watch同时重建；旧checkout或缺cloud overlays可丢失回环绑定/运行元数据。

后续自动应用需与部署共用`CLOUD_STATE_DIR/deploy.lock`，所有mutation同一操作用户。
已有锁文件不得删除重建（会使并发进程锁不同inode）；迁移owner需等所有部署结束。
锁内核验运行imageID与当前提交、保留完整cloud模型，只替换所选服务token env槽，
`--no-build --pull never --no-deps --force-recreate`。运行容器环境无法原地热更新；
每次仍需Compose重建单容器。锁忙应延后重试应用已续期文件并输出稳定pending状态，
不能因重启频率限制把失败静默留到token过期。该安全apply闭环尚未实现，当前
apply失败会令watch退出并由systemd按失败策略重试。生产仍保留人工与可信来源门禁。
