# 官方 GitHub runner 准备验证

用户授权仅准备，不注册、不调整 GitHub 设置、不启动 runner 服务。
本机通过官方 release 页面读取公开版本及 checksum；匿名 GitHub API 返回403，
该失败保留，不以 Git SSH fetch 代替 API 登录态。

官方来源：

- Release：`https://github.com/actions/runner/releases/tag/v2.338.2`。
- 资产：`https://github.com/actions/runner/releases/download/v2.338.2/actions-runner-linux-x64-2.338.2.tar.gz`。
- SHA256：`baebf204307bac6193480852732f0aba2ae97b6c5597c244f4d5558390147c40`。
- 实际下载：228071396 bytes；解包普通文件合计684215259 bytes。
- 本机产物：`/private/tmp/csp-runner-preflight/actions-runner-linux-x64-2.338.2.tar.gz`。

实际 `make cloud-runner-probe` 成功，验证下载SHA256、解包结构、内部符号链接及
`bin/Runner.Listener` 的 ELF64 x86_64。没有运行 Linux 二进制、注册或启动服务。
官方下载包含6个指向归档内部普通文件的npm/corepack链接，工具最后创建链接，
拒绝绝对/越界/硬链接及重复路径；下载最多512MiB，解包最多2GiB。
`svc.sh` 由注册后生成，下载阶段检查 `bin/systemd.svc.sh.template`。

集成分支已经 include 云Make入口：

```bash
make cloud-runner-probe \
  CLOUD_RUNNER_DIR='<当前用户拥有、不可被组/其他用户写的准备目录>' \
  CLOUD_RUNNER_VERSION=2.338.2 \
  CLOUD_RUNNER_SHA256=baebf204307bac6193480852732f0aba2ae97b6c5597c244f4d5558390147c40
```

准备目录已有同版本归档时重新核验后复用。ECS 实际解包使用空目录：

```bash
make cloud-runner-download \
  CLOUD_RUNNER_DIR='<ECS已准备空目录>' \
  CLOUD_RUNNER_VERSION=2.338.2 \
  CLOUD_RUNNER_SHA256=baebf204307bac6193480852732f0aba2ae97b6c5597c244f4d5558390147c40
```

后续 `cloud-runner-register` / `cloud-runner-service` 需要显式授权的平台注册令牌、
专属非root用户和Docker访问权限。本轮没有执行这些操作。

红绿提交：`f60de70`准备入口红→`e5553e9`实现；`c31b1e8`有界下载预算红、
`312b0b8`官方内部链接红→`c4fc1e0`修复。六项bootstrap/runner回归通过。
实际日志为 `/private/tmp/csp-infra-runner-*.log`。最初200MiB上限及拒绝所有链接的
下载/解包失败均保留，最终官方checksum、完整解包和amd64预检成功。
UCG按用户要求没有重复执行。
