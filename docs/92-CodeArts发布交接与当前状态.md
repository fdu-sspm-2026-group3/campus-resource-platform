# CodeArts 发布交接与当前状态

2026-12-09｜REQ-P-015、REQ-P-016、REQ-P-032。

生产发布改走 CodeArts，GitHub 继续负责 PR、测试部署和正式镜像构建。已创建 `csp-production-release` 流水线入口；尚未连接执行资源、保存完整审核配置或执行发布。服务器生产配置已独立准备，生产应用、数据库和卷尚未启动。

## 版本交接

新增 `make release-handoff`，从 GitHub 原 CI 获取正式清单，核验标签归属、质量作业、镜像发布作业、artifact 来源和 ZIP 摘要。交接包包含版本、提交、七个镜像 digest、清单摘要及迁移摘要。它不执行部署，也不作为审批证明。

部署时可传入 `RELEASE_MANIFEST_SHA256`，与审核时记录的清单摘要绑定；不匹配时在 Docker 登录、拉取和启动前失败。该摘要校验不代替真实人工审核。

```bash
make release-handoff VERSION=<B的正式标签> RELEASE_RUN_ID=<B的CI编号> \
  ROLLBACK_VERSION=<A的正式标签> ROLLBACK_RUN_ID=<A的CI编号> \
  RELEASE_HANDOFF_OUTPUT=<仓库外的新文件>
```

正式标签须符合项目版本规范。省略两个回退参数时，仅交接目标版本。调用需要 GitHub 仓库 Actions 读取凭据，经私有环境注入，不能写入命令行或 Git；Make 入口更新受信任的 main 和目标标签，拒绝覆盖既有标签与输出文件。

回退方案要求 A/B 提交不同、六个服务的全部版本化及重复迁移完全相同。新增、修改、删除迁移或符号链接均拒绝生成方案。这是为演示选择兼容版本的保守限制，实际还须验证旧版本运行和业务数据保留。

GitHub `deploy-prod` 要求显式设置 `PRODUCTION_RELEASE_PROVIDER=github` 才执行。默认由 CodeArts 承接生产；镜像发布和测试部署保留原条件。备选 GitHub 路径仍保留原生 environment 审批及来源核验。

## CodeArts 配置

项目：`campus-resource-platform-release`，ID `1f3c154a830243ab8395d75fe96a9e72`。
流水线：`csp-production-release`，ID `78449737df514509a4b85b6521fd4fb3`。
主机集群：`csp-production-ecs`，ID `504cf0d1d51944bd92530405af39a709`，已创建回读，尚无目标主机。自定义资源池列表为空。
使用用户提供的 CodeArts 项目链接，进入持续交付 → 流水线。

已确认原生“人工审核”插件支持项目成员或角色、全部人或任一人审核、超时终止。正确顺序是版本交接核验 → 人工审核 → 生产执行 → 版本及业务核验；回退须另发起一次审核。拒绝、超时、取消或未选择审核任务必须阻止部署，不能配置“忽略结果，流水线继续执行”。

执行连接还未建立。需要真实人类审核账号、受限 ECS 执行资源和 GitHub 只读凭据。界面里的服务信任账号不能作为人类审核人，不上传 ECS root 私钥。不能用自写审核 JSON、`APPROVED=yes` 或 GitHub Runner 临时 token 代替平台审核。

专用 `scripts/codearts_ssh.py` 仅接受四项参数：发布或回退、正式标签、GitHub CI 编号、清单摘要。它串行更新受信任 main 源码，用固定生产路径执行原 Make 入口；拒绝任意 shell、scp、sftp 和额外命令。GitHub 凭据保存在 ECS 私有文件，仅通过进程环境读取；发布输出须包含底层成功结果才确认完成。

ECS 已生成一把独立 RSA 部署密钥（0600），准备独立发布 checkout，并在 `/root/csp-codearts-prepared` 保存待安装的强制命令、sudo 规则与入口脚本；shell 语法和 sudo 规则校验通过。尚未启用 SSH 授权或 sudo 规则，专用私钥尚未保存至 CodeArts。启用后 `csp-codearts` 账号只进入固定解析器，不能获得任意 shell 或 Docker 权限。GitHub 私有 `github.json` 尚未配置，缺少时入口在源码更新和部署前失败。

云端配置加载器会保留并校验镜像读取账号与审核清单摘要，从读取令牌重建仅适用于 GitHub 的进程认证 helper。任意继承的 Git 配置、Compose 路径或脚本环境不会透传，生产环境文件也不能覆盖这些发布控制项。

执行方式仍须核验。CodeArts 主机部署可能包含文件传输和初始化 shell，当前强制命令会拒绝这些操作；不能把已创建主机集群当作连接成功的证据。若原生主机任务不支持固定 SSH 命令，应使用受限执行资源池，而不是放开生产账号的任意 shell。

官方 SDK 已核对运行详情、步骤输出和人工审核接口；通用运行详情没有明确审核人字段。在取得真实记录和受限执行连接前，不添加凭猜测字段放行的服务器审批实现。

## 生产及回退

`/var/lib/csp/prod` 已有独立数据库密码、签名密钥及回执秘密，`tokens.env` 当前为空。生产使用 `csp-prod`、六个 `*_prod` 数据库、独立卷及 3xxxx 端口；测试使用自己的数据库、卷及 2xxxx 端口。

首次发布要通过受控 CodeArts 连接执行原生产 Make 入口，再通过生产身份 API 初始化管理员和服务凭据。执行需有 GitHub 读取凭据及受信任主线 checkout，不能从未合入的本分支启动生产。

版本核验使用 `make info ENV=prod`，并在目标版本的干净 checkout 执行 `make check-deploy-version ENV=prod`；对照清单、七个镜像 digest/OCI revision、六个后端提交及正式 `app.release`。回退后检查 A 版本、原业务记录、PostgreSQL 及数据卷。首次 A、升级 B、回退 A 均须真实执行留证。

## 实际验证

交接、provider 接线、清单摘要和专用 SSH 入口均记录实现前失败结果。60 项生产工具测试联合通过，其中包括六项交接测试和八项 SSH 入口测试。四项云工作流测试通过。新增入口在认证更新前拒绝错误仓库和被修改的工作目录。

配置加载器曾丢失发布上下文。四项真实私有配置测试先失败，修复后通过，覆盖发布账号、摘要、GitHub 认证重建、Actions 令牌兼容、不可信环境覆盖拒绝及无秘密输出。另有三项云生产模型、九项云运行时、五项 M3 配置回归通过。

完整 `make check` 已通过；新增配置接线另外执行上述回归验证。未执行本轮完整 Java `make verify`，不宣称全仓库验证通过。生产连接、正式 A/B 镜像、实际人工审核和回退演练仍未完成。
