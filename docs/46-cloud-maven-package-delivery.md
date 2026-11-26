# 固定源码 package 与缓存交付（REQ-P-014）

两文件实现 `a5351e9`，前置契约 `dc223f2`、红测试 `08178ff`。
主代理已报告无冲突整合为 `423b000`，正在验证其完整package门禁。
只删除 service.Dockerfile 的独立 go-offline 下载步骤，保留完整POM/源码、
受审基础镜像、BuildKit settings secret、同来源cache、native连接/读取超时、
phase时限与真正 package 失败阻断。没有使用旧JAR或吞下载/编译失败。
生产发布仍保留 main/tag/digest 与人工审批门禁，不采用本test缓存作发布证明。

cache coverage改从指定完整Git提交提取root POM与services源码，拒绝symlink与target，
使用该候选的原maven-build.sh执行禁网、offline package，实际编译六服务。
不改tag，不重启watch，不自动调用cloud-deploy-test。

## 已完成证据

- `08178ff`：Dockerfile仍含冗余go-offline、coverage未提取源码/执行package，实际红。
- Make回归：cache8、Maven6、Python兼容3、真实Compose4共21项全部绿。
  日志 `/private/tmp/csp-cloud-cache-package-green.log`。
- 本机受审官方amd64 Maven OCI直接layout、原policy共享cache、完整候选
  `a3668f3c9cb3b1851e0d086cd04d2adf523d126e`：
  warm成功，随后 **network=none 的 package coverage真实成功**。
  `/private/tmp/csp-cloud-cache-package-real.log`输出
  `CLOUD_MAVEN_CACHE_COVERAGE_READY candidate=a3668f3c9cb3b1851e0d086cd04d2adf523d126e`。
  此结果证明该次本机cache状态可编译该候选，不证明任意新候选或空cache一定成功。
- 原go-offline coverage缺16项dependency插件传递JAR，不能据此判定package不可编译。
  本轮改用实际package验证；不无限填充不需要的插件。

## 主执行的归档与步骤

已生成的官方1155件归档：
目录 `/private/tmp/csp-cache-test/test/` 内的 `central-v042` 文件（扩展名 `.tar`），
160788480字节，600/父700。
独立SHA256：
`0f91fe0186692337b8b95c0c81560506f0d7645a16b7c71fbe70cba8337cdbb5`。
归档逐件官方Central HTTPS字节核验，绑定a3668f3和7份POM。

主通过已有正确SSH key/known_hosts转运到runner私有test目录，保持600，
独立核验远端SHA。主代理已报告开始scp，随后上传423b000 operator源码，
以runner同锁seed旧候选a3668f3；尚未收到服务器seed终态。
使用新工具checkout时，旧候选Git对象须仍存在。

```bash
make cloud-maven-cache-seed ENV=test CLOUD=1 PYTHON=python3 \
  CLOUD_STATE_DIR=/var/lib/csp \
  CLOUD_CACHE_ARCHIVE="$VERIFIED_CACHE_ARCHIVE" \
  CLOUD_CACHE_SHA256=0f91fe0186692337b8b95c0c81560506f0d7645a16b7c71fbe70cba8337cdbb5 \
  CLOUD_CACHE_CANDIDATE=a3668f3c9cb3b1851e0d086cd04d2adf523d126e \
  CLOUD_CACHE_OFFLINE_ENV_FILE="$REVIEWED_OFFLINE_ENV_FILE" \
  CLOUD_CACHE_TRUSTED_REGISTRIES=docker.io \
  CLOUD_CACHE_BUILD_LOG_FILE="$PRIVATE_CACHE_BUILD_LOG_FILE"
```

上述三个路径变量必须取真实runner私有文件；不含秘密值。
归档绑定旧候选，不能直接把CLOUD_CACHE_CANDIDATE改成新tag对应SHA，否则应拒绝。
seed旧候选成功后，官方来源cache可供后续新候选使用；**正式源码重建必须在主选择的
新完整SHA checkout，走原cloud-deploy-test与watch hook**，不能沿用旧运行SHA。
原v0.4.2/a3668f3保持不变，新tag与发布记录由主统一创建。

seed持有现有state/deploy.lock，同inode、runner owner、非阻塞独占；busy即失败，
不停止或重启watch，不部署应用。新候选package仍须成功，缺新依赖会阻断。

本代理已恢复主原有SSH key/known_hosts，严格校验连接成功；此前失败不是需要
关闭主机密钥检查。本次最新安排由主负责转运与云seed，因此截至交付：
**本代理未传归档，未执行服务器seed，未部署应用**。
本机扩充的隔离go-offline仓库虽已成功，但未重新导出，不冒充新归档。

```bash
make -f Makefile -f scripts/cloud-tools.mk \
  test-cloud-maven-cache test-cloud-maven test-cloud-python-compat test-cloud-compose \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

AGENTS.md未修改，node_modules未提交，未重复UCG；正常commit hooks通过。
