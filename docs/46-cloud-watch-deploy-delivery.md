# 云test部署四watch停启与提交更新交付（REQ-P-014）

稳定代码：`1f60734`部署hook与runtime、`5ddba83`CI test变量接线。
本分支未修改主代理现有CI文件、Makefile、Compose、cloudconfig业务字段或Java。
主代理已报告ECS四个user unit已安装、运行7291b12、operator c1cb9d7a258b，
所有mutation统一runner与同inode state锁。实际ECS部署由主代理实施。

## 登记文件与参数

`CLOUD_WATCH_DEPLOY_FILE`必须显式指向`CLOUD_STATE_DIR/test`内的登记文件，
runner拥有，父目录700、文件600；只允许project=csp-test和精确四个服务。
每个路径必须是已安装unit的ExecStart正在使用的那份watch.json，不能填新草稿。
下面路径是示意，主代理应替换为四个已安装unit对应的实际路径：

```json
{
  "project": "csp-test",
  "configs": {
    "m1-seat": "/var/lib/csp/test/m1/watch.json",
    "m2-room": "/var/lib/csp/test/m2/watch.json",
    "m3-ticket": "/var/lib/csp/test/m3/watch.json",
    "d-space": "/var/lib/csp/test/d-space/watch.json"
  }
}
```

示意登记文件路径：`/var/lib/csp/test/watch-deploy.json`。
四份配置必须是test、对应service、apply=true、apply_mode=cloud-test、cycles=0，
state_dir=/var/lib/csp，旧apply_commit一致。凭据/token/env全部位于同state/test内；
固定unit名`csp-identity-watch-test-<service>.service`，属于当前runner用户。
hook核验systemctl的FragmentPath和私有unit ExecStart引用对应配置，不扫描或修改
任意home文件、不自动安装unit、不变更脚本路径或凭据，不处理production。

主代理从runner有效用户manager会话调用，保留当前部署的原密钥、离线等参数：

```bash
make cloud-deploy-test ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_STATE_DIR=/var/lib/csp \
  CLOUD_ENV_FILE=/var/lib/csp/test/cloud.env \
  CLOUD_TOKEN_ENV_FILE=/var/lib/csp/test/tokens.env \
  IDENTITY_KEY_DIRECTORY='<UID10001私有test/rsa实际路径>' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<UID10001私有test/receipts实际路径>' \
  CLOUD_OFFLINE_TEST=yes \
  CLOUD_OFFLINE_ENV_FILE='<runner私有test/base-images.env实际路径>' \
  CLOUD_BUILD_LOG_FILE='<runner700目录>/closeout-test-build.log' \
  CLOUD_WATCH_DEPLOY_FILE=/var/lib/csp/test/watch-deploy.json
```

尚未include的独立分支增加`-f Makefile -f scripts/cloud-tools.mk`。
候选v0.4.1-closeout-test应在对应候选checkout执行，最终运行SHA取当前git HEAD，
不能手动写tag简称或operator旧SHA。本hook不替代tag/release记录，也不发布production。

CI已接`cloud-deploy-test-ci`时，在主现有test部署step额外加入：

```yaml
TEST_CLOUD_WATCH_DEPLOY_FILE: ${{ vars.TEST_CLOUD_WATCH_DEPLOY_FILE }}
```

变量值同登记文件实际路径。adapter清除宿主CLOUD_WATCH_DEPLOY_FILE旧值，只映射
显式TEST变量；独立`infra/ci/cloud-deploy-test-step.yml`已含该字段，主代理接入
现有CI且保留已有quality/schema/tool门禁。主代理已报告两笔实现无冲突合入，
现有CI已补此TEST变量并实跑hook、adapter、workflow。production不接此字段。
不设变量时仍是现有手动stop/update/restart方案，不能声称CI会自动更新watch。

## 实际执行与失败边界

1 独占state/watch-deploy.lock，完整核验四份登记与同用户unit，再逐个stop并确认inactive。
   停止发生在取得deploy.lock之前，正在持锁的watch因此可以退出。
2 取得同一state/deploy.lock，核验旧八容器健康、六服务环境与actuator/info同旧SHA，
   然后按原云部署流程构建、启动、检查六服务新SHA。
3 额外核验八容器健康、回环端口和网络、六服务同新SHA；四配置只atomic replace
   apply_commit，其他配置语义不变。整个多文件更新期间四watch均停止。
4 释放原部署锁后重新取得同锁，确认配置未被外部改写且栈仍同SHA，
   reset-failed并逐个restart。结束输出CLOUD_DEPLOYED，恢复标记明确apply=pending。

构建/版本检查失败不更新旧配置；仅旧栈健康且同旧SHA、配置未变化时恢复四watch。
新旧混合SHA、栈未健康或外部改配置时保持停止并显示held-stopped，不伪报恢复成功。
部分写入失败将已写配置回退原字节；无法完整确认时保持停止，交主代理核验。
hook恢复只证明unit已启动，不证明token已应用；watch自己的CLOUD_IDENTITY_APPLIED
可作完成标记，按ENV_NAMES限定自身token与容器环境一致可直接核验应用结果。
当前unit Python默认缓冲、apply标记print没有显式flush，journal暂未出现标记
可能受输出缓冲影响，尚未单独证明原因；不能据此判定apply失败。本轮不改日志代码。
进程被SIGKILL、runner被终止或主机重启期间不保证自动恢复，主代理需核验栈后恢复；
本hook不自动回滚应用镜像，不掩盖构建失败，也不绕过GitHub APIauth缺失。

## 测试证据与观察更正

- `f031f34`三项红于hook缺失，`f6513ba`新增runtime未停止watch红。
  `1f60734`后5项：停锁顺序、成功更新恢复、旧健康失败恢复、部分写入回退、
  外部变更拒绝及runtime接线通过。日志`/private/tmp/csp-watch-hook-runtime-green.log`。
- `adaaf36`新增CI登记测试红于继承宿主prod路径；`5ddba83`后4项adapter/snippet绿，
  生产无登记接线。`/private/tmp/csp-watch-hook-ci-green.log`。
- 临时Ubuntu22.04、Python3.10.12、非root用户：兼容3、原watch5、私有日志3、
  HTTP/pending2、部署hook5，共18项通过。systemctl/Docker为受限transport测试，
  不声称实际ECS unit部署已执行；unit语法systemd249检查退出0。
  此轮容器日志保留在本机临时目录，未上传ECS。
- 最终Make回归：`test-cloud`共67项、`test-identity-tools`32项、
  `test-production`43项全部通过，`check-commits`分支模式6项全通过，命令退出0。
  日志`/private/tmp/csp-watch-hook-final-all.log`。入口为：

  ```bash
  make -f Makefile -f scripts/cloud-tools.mk \
    test-cloud test-identity-tools test-production check-commits \
    PYTHON=/private/tmp/csp-workflow-tools/bin/python
  ```

  此结果是云/凭据/生产门禁专项回归，不代替主代理整合后业务全量验收。
- 主CI6dd917e此前实际1workflow+3adapter共4项，正文写5的计数应更正，不重写旧提交。
  本轮adapter新增登记后自身4项，与workflow组合时才为5项。
- 主代理最初比较共享tokens.env时跨服务比对，后按各服务ENV_NAMES确认
  ownTokensEqual=True四服务、TTL约2540秒，pending为暂态；不记产品缺陷。
  主代理后续确认runtime-ownToken等值；这是应用结果证据，active仍只证明进程状态。
  本代理没有读取或输出ECS实际token，升级后仍需主代理按各服务自身字段重新核验。
- 未重复UCG、未部署ECS/生产或注册GitHubrunner。AGENTS.md保持不变。
