# 云构建私有持久日志交付（REQ-P-014）

实现提交 `b107a67`；新增`scripts/cloud_log.py`，cloud-runtime的普通构建与
OCI离线context构建两分支均接入。未修改cloud_config业务allowed/TOKENS或run，
JSON render、Git、inspect等读操作继续使用原capture返回值。当前ECS任务未被终止。

下次构建在原命令全部参数基础上增加：

```bash
make cloud-deploy-test CLOUD=1 \
  CLOUD_ENV_FILE='<原私有test/cloud.env>' \
  CLOUD_TOKEN_ENV_FILE='<原私有test/tokens.env>' \
  IDENTITY_KEY_DIRECTORY='<原私有test/rsa>' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<原私有test/receipts>' \
  CLOUD_BUILD_LOG_FILE='<仓库外当前操作用户0700目录>/build.log'
```

离线方式继续保留原`CLOUD_OFFLINE_TEST=yes`和`CLOUD_OFFLINE_ENV_FILE`参数。
路径参数通过Make export，运行子进程不需要把此字段加入cloud环境文件。
未指定日志路径则保留旧行为，旧运行进程不会动态切换日志。

父目录必须已存在、当前操作用户拥有且0700；日志不存在创建0600，已有日志要求
0600普通单链接文件，同一文件用非阻塞锁防并发写。允许root操作用户自己的私有
目录，拒绝根目录作为日志父目录、checkout、符号链接、硬链接、其他owner和权限
不安全的文件。失败不修权限、不截断旧日志，不自动创建目录。

stdout/stderr直接合流追加到文件，进程尚未结束即可读取；控制台仅
`CLOUD_BUILD phase=compose status=running|completed|failed|timeout`。
日志可能含构建秘密，仅主代理读取并做安全摘要，完整原文不得贴公开输出。
非零返回`CLOUD_BUILD_FAILED`、超时返回`CLOUD_BUILD_TIMEOUT`，保留完整已写证据。
日志读取/写入失败返回稳定错误，不掩盖下载或构建失败。

```bash
make test-cloud-log test-cloud-runtime test-cloud-python-compat
make test-cloud test-identity-tools check-commits
```

独立分支尚未include时增加`-f Makefile -f scripts/cloud-tools.mk`。
`dd85c32`的日志3项真实红测试，`b107a67`后3日志+8runtime+3兼容全绿；
分别记录在`/private/tmp/csp-infra-cloud-log-{red,green}.log`。
最终Ubuntu22.04临时容器非root Python3.10.12的3日志+5watch+3兼容共11项通过，
证据文件：`/private/tmp/csp-infra-final-python310log`。
没有远端安装或部署，
GitHub runner/Environment配置也未声称完成。

最终全云专项46项、身份工具32项与check-commits全部通过，记录在
`/private/tmp/csp-infra-final-cloud-green.log`。生产43项已单独通过。
更宽make check在前端测试缺少本地vue依赖时失败；共享node_modules链接未修改，
不计为本次infra回归通过。完整make verify的Java旧两槽预期失败见watch交付文档。
