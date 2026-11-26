# 可信官方 runner 归档解包契约（REQ-P-014）

顺序：本契约 → Make红测试 → 实现 → 交付文档。独立于已绿Maven写集。
仅准备文件，不连接GitHub、不注册、不启动runner或systemd。

`make cloud-runner-import` 接受：

| 参数 | 约束 |
| --- | --- |
| CLOUD_RUNNER_ARCHIVE | SSH转运的官方归档绝对路径，仓库外，当前用户拥有，文件600/400，父700；不在目标目录内 |
| CLOUD_RUNNER_VERSION | 官方2x版本，归档名必须为 actions-runner-linux-x64-版本.tar.gz |
| CLOUD_RUNNER_SHA256 | 独立核验的官方归档SHA256，64位小写hex；不是现场重新生成的可信声明 |
| CLOUD_RUNNER_DIR | 已存在的空700目录，当前非root用户拥有，父700且同用户；Linux x86_64 |

归档不下载、不修改；最大512MiB。读取安全fd复制至同owner私有staging，
对复制字节核SHA，再复用已有受限tar解包，检查config、systemd模板与ELF64 x86_64。
完整核验后再次确认目标仍为空且同inode，原子替换为空目标；拒绝已有内容、
注册状态、symlink、硬链接归档、错误SHA和架构。失败保留原空目标和输入归档。
目标安装后仍700，源码解包权限由原unpack规则控制。

SHA及版本必须来自已有官方独立验证。SSH转运不改变来源信任，也不替代校验。
注册仍需要另外取得GitHub token；新入口不处理注册、不调用下载、不扩/opt权限。
原cloud-runner-probe缓存预检能力保持，解包入口单独目标，不冒充注册完成。
