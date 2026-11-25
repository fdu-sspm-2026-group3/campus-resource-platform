# 云构建私有日志契约（REQ-P-014）

`CLOUD_BUILD_LOG_FILE` 为显式可选路径。启用后，cloud test 的 Compose 构建与启动
输出实时追加到当前操作用户拥有的仓库外私有日志，父目录必须已有且为0700，
文件为0600普通文件。拒绝符号链接、硬链接、checkout、其他owner与不安全权限，
不自动修复权限、不截断既有证据。允许当前操作用户为root，但不接受根目录作父目录。

单独 `cloud_log.py` 实现该行为，runtime 两个构建分支调用；不修改cloud_config
业务allowed/TOKENS或原有run返回值。非构建JSON/inspect等读操作继续使用原run。
控制台仅固定phase/status，不回显命令、环境、token或构建原文。完整日志只能由
主代理从私有文件读取并安全摘要。失败和超时保留证据并返回稳定错误。
未指定日志路径时保持既有capture行为。不终止当前ECS构建，下一次显式启用。

提交序列：contract(infra) → test(ci)（实时写入、权限/路径、非零保留红）
→ fix(ci)（module/runtime/Make export）→ docs(docs)（实际结果与调用参数）。
备选直接向控制台流式输出可能带出构建秘密，故采用受限持久日志。
