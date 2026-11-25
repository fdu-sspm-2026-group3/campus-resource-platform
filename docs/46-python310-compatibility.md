# Ubuntu 22.04 Python 3.10 兼容修复

ECS Python 3.10.12 的实际 `cloud-offline-import` 在 `hashlib.file_digest` 处失败。
该 API 为 Python 3.11 新增，本轮不升级服务器 Python。

`e30541d` 先提交兼容红回归：移除新API后 OCI/runner 哈希失败；`2583349`
改为 `hashlib.sha256()` 按1MiB块流式更新，覆盖空文件与跨块文件，并统一 runner
下载及缓存校验。没有改主代理已接的 Compose/cloud_config 字段。

实际验证：

- 本机全部云回归35项通过，日志 `/private/tmp/csp-infra-python310-all-green.log`。
- 本机临时 Ubuntu22.04 容器使用真实 Python3.10.12，3项兼容回归通过，并通过Make
  成功验证已有官方PG OCI归档所有manifest/config/layer/diffID证明。
  日志 `/private/tmp/csp-infra-python310-real.log`。容器已删除，没有修改ECS。
- 所有 `scripts/cloud*.py` 以3.10语法解析并加载成功，无 `tomllib` 或tar filter调用。
  依赖的identity/production/release模块在3.10可加载。托管CI发布器
  `publish_release.py` 的 `extractall(filter="data")` 在Python3.12 CI执行，
  不在Ubuntu云端离线导入路径中调用。

主代理增量合入两个提交后可运行：

```bash
make test-cloud-python-compat PYTHON=python3
make cloud-offline-import ENV=test CLOUD_OFFLINE_TEST=yes \
  CLOUD_TRUSTED_REGISTRIES='<原可信registry>' \
  CLOUD_PROBE_IMAGE='<原reference@digest>' \
  CLOUD_OFFLINE_ARCHIVE='<原归档>' CLOUD_OFFLINE_SHA256='<原归档SHA256>' \
  CLOUD_OFFLINE_IMAGE_KEY=POSTGRES_IMAGE \
  CLOUD_OFFLINE_ENV_FILE='<私有目录>/test/base-images.env'
```

ECS原失败日志：`/private/tmp/csp-cloud-offline-test/postgres-remote-import.log`。
修复后ECS实际重试由主代理执行，不将本机验证记作ECS导入成功。
