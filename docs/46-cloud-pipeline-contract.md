# REQ-P-014 云端运行契约与提交计划

基线 `d9d7abd`，分支 `feature/REQ-P-014-cloud-pipeline`。本任务沿用用户持续实施、
逐块提交授权；仅修改 infra、云端脚本、工作流及独立 docs/46 文档。
不部署、不注册 runner、不修改 GitHub 设置、不推送、不改公共文档或 Makefile。

本契约落实 ADR-0007 §6 的迁移路径，业务 HTTP 契约及数据库模型没有变更。
方案为单台 Ubuntu 22.04 amd64 ECS 上两个独立 Compose project；复用已有生产
来源验证器。备选为增加 Kubernetes，会扩大维护和权限范围，对两套八容器没有收益。

## 运行约束

- 主机至少 4 CPU、15 GiB 内存；文件系统总容量至少 190 GiB（接纳标称 200G、
  实际 197G），可用容量至少 30 GiB。bootstrap 只支持 Ubuntu 22.04 amd64。
- Docker apt 默认官方 HTTPS 源，可显式选择华为 HTTPS docker-ce 源；校验 Docker
  签名密钥指纹，signed-by 隔离信任。下载超时、HTTP 错误、签名失败均终止。
  不自动改用公共镜像加速器，不关闭 TLS，不向 docker 组自动加入用户。
- Compose 至少 2.24.4，并实际验证 `!reset` 和 `!override`。不只比较版本号。
- test/prod 保持 project、network、数据库后缀、volume、2xxxx/3xxxx 端口隔离。
  PostgreSQL 和六个后端只能绑定 127.0.1；Web 默认同样回环，可单独设置入口地址。
- 两套环境上限合计约 7.8 GiB；每个 JVM 512 MiB、PG 640 MiB、Web 128 MiB，
  并设置 CPU、PID 和每容器最多 3×10 MiB 的日志轮转。部署串行锁跨 checkout。
- `CLOUD=1` 为云端入口必填；真实秘密只从仓库外 0600 环境文件及专属
  RSA/回执目录读取。两环境不能共用秘密目录，不输出合成配置或秘密内容。
- 镜像来源通过环境变量提供；需显式可信 registry 列表，拒绝未列入的源和 latest。
  支持自管镜像仓库、可信供应商仓库和 digest，不硬编码实际地址或凭据。
- test 可以在目标主机构建 develop；prod 只运行已有来源验证器认可的 main tag、
  成功 CI 清单、七个 GHCR digest 和 OCI 标签，保留人工审批及回滚门禁。
- runner 仅执行同仓库 develop/tag 的部署作业；PR 保持 GitHub 托管 runner。
  云部署 runner 标签为 `self-hosted, Linux, X64, csp-cloud`。注册为显式 Make
  操作，不能由 bootstrap 自动注册；生产 Environment 必须已有 required reviewers。

## 小步提交和验证

绑定地址的精确定义为 IPv4 `localhost` 的地址，实际 Compose 回归断言检查完整地址。

| 顺序 | 提交 | 验证 |
|---|---|---|
| 1 | contract(infra)：本契约 | 方案和文件范围可审阅 |
| 2 | test(ci)：真实 Compose、bootstrap、锁与 workflow 回归；独立 Make 入口 | A-RED |
| 3 | infra(infra)：云 Compose 与构建来源 | 相应 Compose 红回归转绿 |
| 4 | feat(ci)：安全 Ubuntu bootstrap | 下载失败/密钥拒绝及脚本语法 |
| 5 | feat(ci)：预检、秘密接线与加锁部署 | 本地只读预检及真实进程锁回归 |
| 6 | ci(ci)：云 runner 部署与静态门禁 | workflow 与既有生产门禁回归 |
| 7 | docs(docs)：操作命令与红绿证据 | 全量 Make 验证及 UCG Quick |

每个提交单 scope、有效变更不超过 400 行。测试与实现分开编辑、提交，红测试
提交按 R-15/A-RED 执行；不把预期红测试包装成通过。不使用 hooks 绕过参数。
全仓 `make verify` 的 Java/HTTP 验证与本任务云环境代码验证分别记录。
