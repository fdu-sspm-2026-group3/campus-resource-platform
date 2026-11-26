# 云test同提交安全apply与非root watch交付（REQ-P-014）

代码：`459e7c6`安全apply、`78b05e5`共享锁、`02b9fbc`云watch、
`1592c10`真实Docker验证后的显式swap保留。合入整个分支链，不能仅取入口脚本。
没有修改主代理Compose/cloudconfig业务allowed/TOKENS，也未改Makefile或Java。
主代理报告ECS八容器健康、六服务同`7291b12`；本代理未执行ECS操作。

安全apply与cloud-runtime共用`CLOUD_STATE_DIR/deploy.lock`，只支持test。
锁内核验八容器健康、网络与回环端口，六服务环境和实际actuator/info完整提交一致。
固定所选实际imageID，从Docker inspect保存实际环境、入口命令、用户、资源、
日志、健康和网络，禁止未知权限配置与消费者挂载。冻结JSON仓库外700/600，
Compose仅重建所选服务，`--no-build --pull never --no-deps --force-recreate`。
再次检查同SHA、imageID、环境与配置，其他七容器ID必须没变。失败不打印秘密。

更新槽遵循identity_credentials完整用途；可选cloud.env仅同步M1的
`M1_M2_SERVICE_SUBJECT`、`M1_M3_SERVICE_SUBJECT`及M3的
`M3_SUPERVISOR_USER_ID`，不把新DB密码或其他变化混入已运行容器。
operator源码可以比应用新，显式`CLOUD_APPLY_COMMIT`必须等于实际运行提交。
watch续期后应用，锁忙每2秒重试原token；跨刷新时点再次续期。正常应用失败保持
pending可见，错误提交/不支持配置等永久失败退出，systemd有限重试不会伪报applied。
部署新版本后，主代理必须更新watch的apply_commit并重新审阅/启动unit。

主代理先完成系统与owner准备（这些步骤未由本代理执行）：

- 专属`csp-runner`，已有Docker访问能力；用户manager/linger及
  `/run/user/<uid>`可用，保留root SSH。Docker组具有root等效权限。
- 稳定可读的operator checkout，不需要修改其HEAD到应用SHA。
- `CLOUD_STATE_DIR`700和已有`deploy.lock`600迁给runner；先等所有部署结束，
  对同一锁文件chown，不删除重建。后续所有cloud mutation用同一操作用户和锁路径。
  root旧部署进程持锁时不要改变owner；root后续再用原严格owner门禁会被拒绝。
- 每环境配置、服务凭据、token输出：runner拥有的700父目录600文件。凭据文件是
  已发行/导入后的active服务账号，不需把管理员密码交给watch。
- RSA/receipt保持UID10001的独立700目录，不迁给runner或放宽文件权限。新apply
  读取Docker运行事实而非密钥文件，支持此边界；旧cloud-doctor的直接stat仍有
  跨owner遍历限制，完整部署迁移需主代理另行接线。

以下命令在已经可用的runner用户会话中通过Make执行；主集成Make已include。
尚未include的独立分支增加`-f Makefile -f scripts/cloud-tools.mk`。
当前运行完整SHA为`7291b12b3a5011004add06b4db52f56427a96623`；后续部署改变需同步。

```bash
make cloud-identity-apply ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_STATE_DIR=/var/lib/csp \
  CLOUD_APPLY_COMMIT=7291b12b3a5011004add06b4db52f56427a96623 \
  CLOUD_ENV_FILE=/var/lib/csp/test/cloud.env \
  IDENTITY_TOKEN_ENV_FILE=/var/lib/csp/test/tokens.env \
  IDENTITY_SERVICE=m1-seat
```

同一入口依次对`m2-room`、`m3-ticket`、`d-space`调用；既有token无变化时不重建，
但仍验证全栈事实。先手动核验一次，再启用各watch，避免初次安装集中重建。
本入口不使用Compose文件、离线contexts、build镜像、registry登录或GitHub API。

每服务独立watch.json，例子只含路径与运行事实，不含token：

```json
{
  "environment": "test",
  "service": "m1-seat",
  "credentials_file": "/var/lib/csp/test/m1/credentials.json",
  "token_file": "/var/lib/csp/test/m1/token.json",
  "token_env_file": "/var/lib/csp/test/tokens.env",
  "apply": true,
  "apply_mode": "cloud-test",
  "apply_commit": "7291b12b3a5011004add06b4db52f56427a96623",
  "state_dir": "/var/lib/csp",
  "env_file": "/var/lib/csp/test/cloud.env",
  "cycles": 0
}
```

test默认身份接口localhost:28084；可显式base_url，非回环HTTP拒绝。
m2/m3/d-space各自凭据/token文件，环境内共用tokens.env，原子文件锁保留其他服务。
其他环境独立文件与unit。生产autoapply继续拒绝；生产门禁和runner注册不在此流程。

```bash
make cloud-identity-watch-prepare PYTHON=python3 \
  IDENTITY_WATCH_PYTHON=/usr/bin/python3 \
  IDENTITY_WATCH_CONFIG_FILE=/var/lib/csp/test/m1/watch.json \
  IDENTITY_WATCH_UNIT_DIR=/home/csp-runner/private/units

make cloud-identity-watch-install PYTHON=python3 \
  IDENTITY_WATCH_PYTHON=/usr/bin/python3 \
  IDENTITY_WATCH_CONFIG_FILE=/var/lib/csp/test/m1/watch.json \
  IDENTITY_WATCH_UNIT_FILE=/home/csp-runner/private/units/csp-identity-watch-test-m1-seat.service
```

prepare不安装。主代理审阅unit后install通过`systemctl --user`写入当前用户目录、
daemon-reload与enable --now；unit没有User=或token Environment，安装拒绝root。
从root SSH切换操作用户时，主代理需传正确HOME、XDG_RUNTIME_DIR以及用户bus地址，
不能仍用root的systemctl环境；本工具不会创建用户、改linger或启动系统manager。
一次准备/安装一个服务，健康与提交核验后再装下一项。

验证：

- `97b6ac6`安全入口真实Make红；`6c4d155`HTTP锁忙watch红。
- 云专项52项、身份工具32项、生产门禁43项全部通过，日志
  `/private/tmp/csp-safe-watch-all.log`。提交≤400行、scope与正常hooks检查通过。
- 真实Ubuntu22.04临时容器，非root Python3.10.12：兼容3、原watch5、
  私有日志3、云HTTP/pending2共13项通过。`/private/tmp/csp-safe-watch-python310log`。
- `make test-cloud-snapshot-docker CLOUD_SNAPSHOT_PROBE_IMAGE=csp-test-web:latest`
  本机临时Docker项目，已有本地镜像、不拉取，实际重建后imageID、健康、token、
  美元字面环境、CPU/内存/swap/日志/命令保留；显式384MiB swap曾红于退成256MiB，
  `1592c10`修复后绿。`/private/tmp/csp-safe-snapshot-swap-{red,green}.log`。
  本机镜像arm64，此probe验证Compose语义；ECS入口仍严格要求运行Linux/amd64镜像。
- 没有重跑Java完整suite：此前范围外旧两槽撤销期望与前端共享依赖问题由主代理
  新gate/fixture修复，本工作区不覆盖。未重复UCG，沿用用户先前明确指令。
- 未部署watch、注册GitHubrunner或操作生产；APIauth缺失仍是runner注册阻塞。
