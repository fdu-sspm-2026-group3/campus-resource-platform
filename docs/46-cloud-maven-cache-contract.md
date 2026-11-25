# test 官方 Maven cache 转运契约（REQ-P-014）

仅新增一个归档工具与 cloud-tools.mk 入口；不修改 Dockerfile、生产、业务或部署流程。
顺序：契约 → Make红测试 → 实现 → 真实证据与交付。

`cloud-maven-cache-export/verify/seed` 三入口均要求 ENV=test、CLOUD=1。
参数统一使用 CLOUD_CACHE_*，不伪装成 Maven runtime 策略，不改变官方默认 cache key。

| 参数 | 用途 |
| --- | --- |
| CLOUD_CACHE_REPOSITORY | 本机 Maven repository，export只读 |
| CLOUD_CACHE_ARCHIVE | 仓库外test私有父700中的归档绝对路径，owner当前用户、600，export不覆盖 |
| CLOUD_CACHE_SHA256 | verify/seed时的独立归档SHA256 |
| CLOUD_CACHE_CANDIDATE | 已存在完整40/64位Git候选提交，归档绑定该提交与所有POM哈希 |
| CLOUD_CACHE_OFFLINE_ENV_FILE | seed使用已受审Maven OCI导入env/proof/layout |
| CLOUD_CACHE_TRUSTED_REGISTRIES | seed沿用OCI来源精确registry allowlist |
| CLOUD_CACHE_BUILD_LOG_FILE | seed私有构建日志，沿用700/600限制 |

export只选各目录 `_remote.repositories` 中 `文件名>central=` 的 JAR/POM。
本地安装、settings/auth、metadata、lastUpdated、临时overlay、symlink及未知路径排除。
每件文件SHA256必须等于官方 `https://repo.maven.apache.org/maven2/` 直接TLS下载字节的
SHA256，禁止重定向、禁用TLS、fallback或无核验归档；有限超时与有限并发。
发现不匹配立即失败，不输出文件内容或设置。重建central marker，归档manifest记录
相对路径/大小/哈希/候选/POM哈希和官方来源，归档有独立SHA。

verify先核归档SHA，再核manifest来源/候选/POM、所有成员路径/类型/数量/大小/哈希，
禁止escape、link、额外成员与重复路径。秘密不会进入归档或Docker context。
seed仅官方默认Maven policy，拒绝mirror；复用cloud_config.offline_values的Maven
OCI proof/layout/digest，必须linux/amd64，不以RepoDigest伪造来源。

生成私有临时Dockerfile，按原policy cache scope、sharing=locked把已核文件填入
BuildKit cache；不直接访问Docker内部cache路径、不改现有服务Dockerfile。
对固定候选POM与原maven-build.sh执行 `--network=none` 的 go-offline。
cache填充与coverage检查分开：coverage失败不能声称依赖完整，不能自动发起公网重试。
缓存是test加速材料，不是CI产物、生产镜像或已构建候选。
成功后仍由主代理按原完整候选source rebuild、watch锁与部署入口执行，不能替代。

本机允许实际export与隔离BuildKit验证；SSH传输、ECS seed及任何部署由主安排。
归档SHA来自本机已核导出，通过既有SSH主机密钥校验传输，不修改RSA/receipt权限。
