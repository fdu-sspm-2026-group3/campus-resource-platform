# 云test身份凭据安全应用契约（REQ-P-014）

新入口仅test、显式完整`CLOUD_APPLY_COMMIT`，允许operator工具代码比运行应用新。
锁内检查csp-test八个既有容器、六后端同提交、健康与回环绑定；固定所选运行imageID，
从Docker inspect重建所选服务实际配置，不从operator checkout合成应用配置。
只改该服务全部token槽；可从受限cloud.env显式同步M1两service subject与M3 supervisor，
其余环境、镜像、端口、资源、卷、网络、命令与健康检查必须保留。未知运行特性拒绝。

共用`CLOUD_STATE_DIR/deploy.lock`，复用同inode、当前用户700目录600锁；root迁移owner
由主代理等待所有mutation结束再执行。非rootwatch不读取UID10001身份密钥目录，
不会触碰d-identity重建、生产、runner注册。Compose仅选定服务，
`--no-build --pull never --no-deps --force-recreate`，结果再核验六服务同SHA与目标配置。
冻结JSON/token不输出，私有临时文件700/600，命令失败稳定错误，无秘密回显。

watch配置apply_mode=cloud-test、apply_commit、state_dir；无需Compose源/离线contexts。
续期与应用分开；锁忙不重新登录、不退出，由循环保留pending并重试，
等待跨过刷新时点则先再次续期。应用成功后才报applied，失败不得声称容器已更新。
生产自动应用继续拒绝。仅文件刷新模式、既有dev流程保持兼容。

提交序列：
1 contract(infra)：安全边界、同SHA与待应用状态。
2 test(ci)：真实子进程Docker替身协议、真实Compose解析、共享锁与pending HTTP红。
3 feat(ci)：运行配置冻结与Make入口；共享锁抽出；watch接线及pending循环分块。
4 docs(docs)：红绿证据、非root配置与主代理部署命令。

备选按新checkout的Compose应用会改变运行参数和源码元数据，因此采用运行事实快照。
本代理只做本机验证，不操作ECS；APIauth缺失仍不能声称GitHubrunner已注册。
