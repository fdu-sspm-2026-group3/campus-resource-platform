# test 基础镜像 OCI 离线转运交付

本轮在 `e5be810` infra 收口后追加，沿用用户明确授权。只操作本机 Docker，
没有远端 SSH 传输、ECS 导入或云部署；这些由主代理执行并记录。

## 证明链

`cloud-offline-export` 使用 HTTPS registry API 按用户提供的完整单平台 digest 下载
原始 manifest，验证 bytes SHA256；再下载 config 和 layers，验证每个 descriptor
SHA256/长度。只接受 config 的 Linux/amd64。Docker Hub 的匿名 Bearer token
仅从官方 auth.docker.io 取得，不发送至 CDN；其他认证域须明确指定。

OCI tar 保存原始 manifest、config、压缩 layers、index 与来源 reference。
`cloud-offline-import` 校验独立归档 SHA256、原 manifest digest、config/所有 layers
哈希，并解压核对 config.rootfs.diff_ids，然后生成 Docker load 格式。
不把本地标签或 Docker 自动产生的本地 RepoDigest 作为官方 registry 证明。

Docker 29 containerd 的 `.Id` 是导入 manifest digest，经典 Docker 可能使用 config
digest。工具不假设两者相等：inspect 核对平台和 RootFS，再 Docker save 回导原始
config，核对 config SHA256，最后记录该 daemon 的实际 `.Id`。

PG 运行使用实际 image ID；Maven/JRE/Node/nginx 的 Dockerfile FROM 无法直接使用
image ID，因此构建使用已核验 OCI layout 的 `additional_contexts`，从原 blobs
解析固定 manifest。test 冻结 Compose JSON 为 0600 临时文件。生产拒绝该来源。

## 最小 Make 参数

集成分支已经 include `scripts/cloud-tools.mk`。独立分支需在 make 后增加
`-f Makefile -f scripts/cloud-tools.mk`。所有操作均显式
`ENV=test CLOUD_OFFLINE_TEST=yes`。

```bash
make cloud-offline-export ENV=test CLOUD_OFFLINE_TEST=yes \
  CLOUD_TRUSTED_REGISTRIES='<可信registry主机名>' \
  CLOUD_PROBE_IMAGE='<registry/repository>@sha256:<已核验amd64单平台digest>' \
  CLOUD_OFFLINE_ARCHIVE='<本机0700目录>/base.oci.tar'
```

导出不接受 multiarch index digest；主代理应从可信 registry manifest 确认实际
amd64 单平台 digest。工具不会生成或猜测可信来源。输出归档 SHA256，后续步骤
使用同一来源 reference 与该 SHA256。

```bash
make cloud-offline-send ENV=test CLOUD_OFFLINE_TEST=yes \
  CLOUD_TRUSTED_REGISTRIES='<可信registry主机名>' \
  CLOUD_PROBE_IMAGE='<完整原reference@digest>' \
  CLOUD_OFFLINE_ARCHIVE='<本机归档>' \
  CLOUD_OFFLINE_SHA256='<导出得到的SHA256>' \
  CLOUD_OFFLINE_SSH_TARGET='<已有known_hosts的用户@服务器>' \
  CLOUD_OFFLINE_REMOTE_ARCHIVE='<已存在私有目录>/base.oci.tar'
```

SSH 禁止关闭主机密钥校验，目标归档不能已存在，上传后再查远端 SHA256。
传输不自动执行 import/deploy。远端父目录由主代理预置为 0700。

```bash
make cloud-offline-import ENV=test CLOUD_OFFLINE_TEST=yes \
  CLOUD_TRUSTED_REGISTRIES='<可信registry主机名>' \
  CLOUD_PROBE_IMAGE='<完整原reference@digest>' \
  CLOUD_OFFLINE_ARCHIVE='<远端归档>' \
  CLOUD_OFFLINE_SHA256='<原SHA256>' \
  CLOUD_OFFLINE_IMAGE_KEY=POSTGRES_IMAGE \
  CLOUD_OFFLINE_ENV_FILE='<私有目录>/test/base-images.env'
```

五种允许的 key：`POSTGRES_IMAGE`、`MAVEN_IMAGE`、`JRE_IMAGE`、`NODE_IMAGE`、
`NGINX_IMAGE`。每镜像重复 export/send/import，共用 `base-images.env`。
导入保留对应 OCI layout 和 0600 证明回执，重复导入不覆盖不一致 layout。
`base-images.env` 父目录必须 0700，路径中必须有独立 `test` 段。

```bash
make cloud-deploy-test ENV=test CLOUD=1 CLOUD_OFFLINE_TEST=yes \
  CLOUD_OFFLINE_ENV_FILE='<私有目录>/test/base-images.env' \
  CLOUD_ENV_FILE='<私有目录>/test/cloud.env' \
  CLOUD_TOKEN_ENV_FILE='<私有目录>/test/tokens.env' \
  IDENTITY_KEY_DIRECTORY='<私有目录>/test/rsa' \
  IDENTITY_RECEIPT_KEY_DIRECTORY='<私有目录>/test/receipts' \
  CLOUD_STATE_DIR='<当前部署用户拥有的0700状态目录>'
```

`cloud.env` 仍需至少 24 字符 PG 密码和原始 registry allowlist。
由 offline 文件覆盖的五个镜像字段可以留空。Java 密钥/回执 owner 为 UID 10001。
只读检查可先使用 `make cloud-doctor ENV=test CLOUD=1` 并传入相同秘密路径。

## 本机实际证据

官方 PG 来源 digest 由主代理从可达 Docker Hub 取得：
`docker.io/library/postgres@sha256:9d9e487c1bd6413c52ccb3c02f46c8e37fa1e1d1a32a84519eb4e68d0ad1da30`。
本代理使用 Make 实际下载全部官方对象、校验并生成：

- 本机归档目录为 `/private/tmp/csp-offline-transfer/`，文件名由 `postgres-amd64`
  加 `.oci.tar` 组成；约 111 MiB，0600。
- 归档 SHA256：`922890973a83226d1779064ebd57656d6637649eff61ca81308dad54755606eb`。
- 原 config digest：`sha256:a3c40a6a77a9a545ed6d766860c45f82ab8bc254148266e56c4139f91beec635`。
- 本机 Docker 实际 image ID：`sha256:69444c05f5a13fd957843df216b3afbc340b265c143d772a9c9e657d14924d4a`。
- `/private/tmp/csp-offline-transfer/test/base-images.env` 及同目录 proof.json，
  记录原来源、config digest、归档 SHA256 和实际 loadedImageId。

PG 在本机实际导入及重复导入都通过；原 config 和 RootFS 均匹配。
直接 `FROM sha256:<imageID>` 实测失败，日志保留；使用相同 OCI blobs 的
amd64 build context 实际构建通过。这不等于 Maven/npm/apt 网络依赖全部就绪。
离线归档只解决基础镜像下载；Dockerfile 内 Maven/npm/apt 下载失败仍直接失败。

红绿提交：

| 提交 | 证据 |
|---|---|
| `280b30a` | 契约先行 |
| `b093991` | 六项测试实际 4 失败、2 except 边界通过；提交正文“全部失败”在后续提交纠正 |
| `5e498d8`、`b7b7165` | Docker29实际ID及本地RepoDigest夹具修正，保留首次失败日志 |
| `20a4c51`、`460c567` | OCI/registry 实现和转运入口，六项回归全绿，含实际 Docker load/save |
| `0c9b826` → `e27d8c5` | test image ID消费及prod拒绝，先红后绿 |
| `c72dc9e` → `795a074` | 已核验OCI layout实际amd64构建，先红后绿 |
| `ec9395c` | 重复导入幂等及config/loaded标识分离，本机官方PG实际重复导入通过 |

最终 `make test-cloud` 29 项通过；提交规范六项硬门禁通过。
原完整 infra 验证日志为 729 项 Java 零失败/错误/跳过，追加离线代码没有修改 Java。
原始日志：`/private/tmp/csp-infra-offline-*.log`。UCG 按用户要求没有重复执行。

## 剩余条件

- 主代理实际 SSH 上传、ECS import、四种其他基础镜像准备及完整 cloud test 部署。
- 来源必须是主代理认可的供应商原始 manifest digest；本地生成的 receipt 是一致性
  记录，不是可信 CI 签名，不用于生产。
- Runner 注册和 GitHub Environment reviewers 等平台配置仍未执行。
- 契约门禁 sidecar 是后续独立任务，没有在本轮创建。
