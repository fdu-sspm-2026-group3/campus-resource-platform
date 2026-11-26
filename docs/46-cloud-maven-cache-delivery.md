# 官方 Maven cache 转运交付（REQ-P-014）

工具实现 `aa3971d`，契约 `367cd33`，Make/红测试 `06f7301`，
只读context修订 `d6abdcb`/`b2ab7dc`，cache replay红测试 `a762976`。
只新增一个工具与Make入口，不修改现有Dockerfile、业务、生产或候选tag。
后续package优化契约 `dc223f2`已登记，尚未计为本次实现。

## 已生成归档与事实

- 本机目录：`/private/tmp/csp-cache-test/test/`，文件名为`central-v042`加`.tar`扩展名，owner当前用户，600/父700。
- 大小：160788480字节；1155个JAR/POM，逐件与官方Central HTTPS直接返回字节SHA256一致。
- 独立归档SHA256：`0f91fe0186692337b8b95c0c81560506f0d7645a16b7c71fbe70cba8337cdbb5`。
- 固定候选：`a3668f3c9cb3b1851e0d086cd04d2adf523d126e`，绑定其7份POM哈希。
- 只取`文件名>central=`，不含本地install、settings/auth、lastUpdated或临时overlay。
  重建来源marker；官方TLS校验失败或字节不一致拒绝导出，不使用公共加速器。

主实际v042构建达到phase600秒、exit124、`CLOUD_BUILD_FAILED`，watch已恢复pending。
这证明phase超时，不能单凭exit124证明单个artifact读取停滞；本代理未取得私云日志。
原native读取超时行为已有真实测试证据，不能把phase超时等同超时参数失效。

## 主可执行入口

本机生成、验归档：

```bash
make cloud-maven-cache-export ENV=test CLOUD=1 \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  CLOUD_CACHE_REPOSITORY=/Users/bytedance/.m2/repository \
  CLOUD_CACHE_ARCHIVE="$VERIFIED_CACHE_ARCHIVE" \
  CLOUD_CACHE_CANDIDATE=a3668f3c9cb3b1851e0d086cd04d2adf523d126e

make cloud-maven-cache-verify ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_CACHE_ARCHIVE="$VERIFIED_CACHE_ARCHIVE" \
  CLOUD_CACHE_SHA256=0f91fe0186692337b8b95c0c81560506f0d7645a16b7c71fbe70cba8337cdbb5 \
  CLOUD_CACHE_CANDIDATE=a3668f3c9cb3b1851e0d086cd04d2adf523d126e
```

export不覆盖已有文件，不需重新执行上述已完成export。独立未include分支增加
`-f Makefile -f scripts/cloud-tools.mk`。SSH传输由主使用已有正确known_hosts；
主需要独立核验传输后归档SHA，不接受关闭主机密钥检查。

ECS以runner用户、已有同inode state锁执行，保留既有合法OCI proof/layout权限：

```bash
make cloud-maven-cache-seed ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_STATE_DIR=/var/lib/csp \
  CLOUD_CACHE_ARCHIVE="$VERIFIED_CACHE_ARCHIVE" \
  CLOUD_CACHE_SHA256=0f91fe0186692337b8b95c0c81560506f0d7645a16b7c71fbe70cba8337cdbb5 \
  CLOUD_CACHE_CANDIDATE=a3668f3c9cb3b1851e0d086cd04d2adf523d126e \
  CLOUD_CACHE_OFFLINE_ENV_FILE='<已有runner私有test官方基础镜像env>' \
  CLOUD_CACHE_TRUSTED_REGISTRIES=docker.io \
  CLOUD_CACHE_BUILD_LOG_FILE='<runner700私有目录>/cache-seed.log'
```

路径均需替换成实际文件。归档需要在test路径内、600/400/父700，同用户。
候选Git对象必须存在，归档候选/POM一致才执行。
mirror三变量必须未设置；cache scope严格复用官方默认policy：
`csp-maven-test-d7315f3988ad7a1417d15cd089881d83811f74707a78c553667b40e4f6d9a4c1`。
源码运行SHA仍由主在原`cloud-deploy-test`执行完整candidate rebuild，seed不部署应用。

seed读取已核Maven OCI原manifest/config/layout，复用既有proof检查，
生成临时Dockerfile和只读公开cache context。所有warm/coverage RUN network=none。
获取**现有**state/deploy.lock的非阻塞独占锁，忙则`CLOUD_DEPLOYMENT_BUSY`，
不替换锁inode、不停止watch、不注册runner。root/runner不能混用owner。
不使用BuildKit secret装大归档；真实500KiB限制已导致首轮失败，现已改readonly bind。
不对cache步骤使用no-cache-filter，以公开replay参数使步骤重新执行并保留cache mount。

## 实测结果与未完成

- 5项初始红于工具缺失；bind/replay各追加真实红测试。
  最后7项归档回归与3项Python3.10语法/API测试绿。
- export1155件官方逐件校验成功、Make verify成功：
  `/private/tmp/csp-cloud-cache-export-real.log`、`/private/tmp/csp-cloud-cache-verify-real.log`。
- 本机原官方Maven OCI直接验证原始归档/layout后BuildKit warm成功；
  Docker load曾失败于本机containerd ingest rename，不反复load、不绕OCI信任。
- 原1155件禁网go-offline coverage失败：
  `MAVEN_CACHE_COVERAGE_INCOMPLETE`，缺16个dependency插件传递JAR。
  replay修补后parent POM已命中，明确不是原归档缺parent。
  日志`/private/tmp/csp-cloud-cache-seed-replay-real.log`，私详细日志
  `/private/tmp/csp-cache-test/test/seed-local.log`。
- 本机隔离仓库按同候选、仅官方Central执行go-offline，2分34秒BUILD SUCCESS，
  `/private/tmp/csp-cloud-cache-warm-local.log`。新增文件尚未重新导出官方核验归档，
  不能把此结果作为1155件归档coverage成功或ECS已seed成功。
- SSH只读连接仍返回255，原因host key verification failed；本代理未传归档、
  未执行ECS seed/部署，需主复用原正确SSH配置协调。未关闭校验、未新增未知主机信任。

生产拒绝此工具；归档不作为生产产物或可信CI完成证明。
package coverage优化和新候选部署另行交付，本轮不改既有tag。
