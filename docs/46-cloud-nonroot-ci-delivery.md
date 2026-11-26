# 云nonroot准备、密钥预检与CI离线接线交付（REQ-P-014）

代码提交：`78955ae`密钥probe、`81071de`操作用户准备、
`e9947a4`同inode state移交、`bc2c062`独立CI离线adapter。
全部正常hooks、单scope、源码<=400行；没有修改主代理现有CI文件或Makefile，
cloud_config只改key_directories，不修改业务allowed/TOKENS。
主代理报告已用Make创建csp-runner UID1000、Docker组与linger，正在移交state，
秘密继续UID10001；本代理未执行ECS操作或修改GitHub设置。

## Make准备与移交

在root会话显式执行；root SSH保留。prepare只创建/核验指定非系统账号，
0700独立home、Docker组、linger，不安装依赖包、不递归chownhome、不配置sudo，
不迁state、不启动runner/watch。需要Ubuntu22.04、已有docker组和loginctl工具。

```bash
make cloud-operator-prepare CLOUD_OPERATOR_USER=csp-runner

make cloud-state-transfer PYTHON=python3 \
  CLOUD_STATE_DIR=/var/lib/csp CLOUD_STATE_TRANSFER_USER=csp-runner
```

transfer要求state700和既有deploy.lock600、普通单链接、owner一致为root或目标用户；
非阻塞独占同一inode后，只fchown两个已打开对象。锁忙、锁不存在或不安全路径拒绝，
不创建/删除/替换锁、不遍历目录、不迁内层配置与秘密；重复执行保持inode。
先等所有部署/apply退出再移交，后续所有mutation统一runner和相同state路径。
主代理另行精确迁移cloud.env、tokens.env、离线env/proof/layout等部署文件给runner，
父目录700文件600；禁止递归chown包含RSA/receipt的整个state树。

## nonroot密钥预检

root保持原secret_file直接校验。nonroot只检查环境目录自身UID10001/700、
父路径和无符号链接，不stat/read其内秘密字节。Docker daemon把两目录只读挂载，
probe以10001:10001、无网络、read-only rootfs、cap-drop ALL、no-new-privileges、
256MiB/0.5CPU/64PID运行，--pull never，不初始化或写文件。
容器内要求csp真实UID10001、目录700、文件600/400、owner10001、单链接普通文件；
已有Javainspect检查RSA私公钥配对与回执格式，只返回公开kid/回执SHA256指纹。
错误输出被capture并转稳定错误，不回显stderr或秘密内容。

默认从当前环境健康d-identity容器选择实际imageID，要求其两只读bind挂载来源
与配置路径一致。本地image inspect必须Linux/amd64、SERVICE_NAME=d-identity、
用户csp/10001。尚无运行容器时，操作者可明确指定已存在且已审核的身份imageID，
例如在原部署命令上增加`CLOUD_KEY_PROBE_IMAGE=sha256:<64位实际imageID>`。
该参数不能是tag，工具不拉取镜像，不把probe当CI来源或生产批准证明。
RSA/receipt仍UID10001的独立700目录600/400文件，无runner文件读权限。

runner现有Make入口继续使用，默认无需新增密钥probe参数：

```bash
make cloud-doctor ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_ENV_FILE='<runner私有test/cloud.env>' \
  CLOUD_TOKEN_ENV_FILE='<runner私有test/tokens.env>' \
  IDENTITY_KEY_DIRECTORY='<UID10001私有test/rsa>' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<UID10001私有test/receipts>' \
  CLOUD_OFFLINE_TEST=yes CLOUD_OFFLINE_ENV_FILE='<runner私有test/base-images.env>'

make cloud-deploy-test ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_STATE_DIR=/var/lib/csp \
  CLOUD_ENV_FILE='<runner私有test/cloud.env>' \
  CLOUD_TOKEN_ENV_FILE='<runner私有test/tokens.env>' \
  IDENTITY_KEY_DIRECTORY='<UID10001私有test/rsa>' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<UID10001私有test/receipts>' \
  CLOUD_OFFLINE_TEST=yes CLOUD_OFFLINE_ENV_FILE='<runner私有test/base-images.env>' \
  CLOUD_BUILD_LOG_FILE='<runner700目录>/test-build.log'
```

独立分支未include时增加`-f Makefile -f scripts/cloud-tools.mk`。
部署冻结JSON仍由现有runtime在state700临时目录以600创建，runner可写；
真实Linux权限测试同时验证了秘密不可读与state写入。

## 独立CI步骤接线

当前cloud-deploy-test实际调用execute("deploy","test")，配置/profile/project/端口均
由该test参数选择，因此Make默认ENVdev不会部署dev。新CI仍显式ENV=test。
主代理把`infra/ci/cloud-deploy-test-step.yml`替换到现有deploy-test部署step：
保留job的quality/schema/tool gates、develop push、runner ready、自托管标签、
environment=test、统一concurrency且cancel-in-progress=false；production step不变。
此snippet没有自动生效，需主代理接入现有CI文件。

```yaml
TEST_CLOUD_OFFLINE_ENABLED: ${{ vars.TEST_CLOUD_OFFLINE_ENABLED }}
TEST_CLOUD_OFFLINE_ENV_FILE: ${{ vars.TEST_CLOUD_OFFLINE_ENV_FILE }}
TEST_CLOUD_KEY_PROBE_IMAGE: ${{ vars.TEST_CLOUD_KEY_PROBE_IMAGE }}
TEST_CLOUD_BUILD_LOG_FILE: ${{ vars.TEST_CLOUD_BUILD_LOG_FILE }}
```

`TEST_CLOUD_OFFLINE_ENABLED=true`必须与非空env路径成对；false/空必须无路径。
服务器事先已有受审归档导入结果、proof和OCI layout才可开启。adapter清除宿主残留
CLOUD_OFFLINE_*，不接受直接contexts；原offline_values继续校验原registry引用、
receipt/imageID、layout manifest哈希和test-only，推导additional_contexts。
参数错误或Hub不可达失败仍会终止，不回退加速器或伪造可信digest。

`cloud-deploy-test-ci`只接受实际GITHUB_ACTIONS=true、push、refs/heads/develop，
要求checkout HEAD==GITHUB_SHA，递归Make明确ENVtest/CLOUD1。
可选TEST_CLOUD_KEY_PROBE_IMAGE映射固定本地身份imageID；不配置时按环境运行容器选择。
可选TEST_CLOUD_BUILD_LOG_FILE映射私有构建日志路径；不向production注入离线变量。
GitHub Variables和runner注册由主代理实施，本代理未配置平台，APIauth仍缺失。

## 红绿证据与限制

- `1032c38`密钥回归红于nonroot直接stat秘密和probe缺失，root旧路径绿；
  `78955ae`后5项协议/路径/只读挂载测试和3项Python兼容通过。
- 临时Ubuntu22.04实际Python3.10.12、UID10002：
  读取UID10001两秘密PermissionError，metadata/Docker协议成功、state700/600写入成功。
  `/private/tmp/csp-key-real-nonroot.log`。
- 真实Docker临时卷：UID10001只读inspect仅公开标识，UID10002拒绝。
  本机旧镜像csp为UID1000或缺命令，记录真实失败；验证用已有本地镜像派生临时镜像，
  修正测试用户映射并复制已有JAR，无网络构建，不拉取，未改变业务镜像或容器。
  `/private/tmp/csp-key-real-docker-green.log`。本机arm64只验证Java/只读语义，
  ECS实际probe要求Linux/amd64；旧镜像失败不得用放宽权限绕过。
- `89ad509`准备入口红，临时Ubuntu真实useradd/home/docker group幂等及
  root/保留账号拒绝、实际flock busy/同inode移交/内层秘密不变共2项绿。
  loginctl只用transport替身，容器没有systemd manager；未声称实际linger部署完成。
  `/private/tmp/csp-operator-linux-green.log`。
- `f324baa`CI红于adapter/snippet缺失；`bc2c062`后3项临时Git仓库真实Make测试与
  3项Python兼容绿。`/private/tmp/csp-ci-offline-final-green.log`。
- 最终云专项61项、身份32项、生产门禁43项及提交规范检查全部通过，
  `/private/tmp/csp-infra-operator-ci-all.log`。独立真实Docker Java probe末轮仍通过，
  `/private/tmp/csp-key-docker-final.log`。
- 未重复UCG；没有修改Java或运行完整Javasuite，本轮改动只涉及infra/cloud脚本。
  未远端安装、启动watch、注册runner、操作生产或发布变更。
