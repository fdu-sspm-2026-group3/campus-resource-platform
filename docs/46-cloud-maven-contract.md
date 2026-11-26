# 云 test Maven 下载配置契约（REQ-P-014）

本轮只调整 infra 构建与云 test 配置，不修改业务 POM、源码、数据库或生产发布门禁。
提交序列：本配置契约 → Make/CI/真实 Maven 超时红测试 → 实现 → 交付证据。

## 配置与入口

| 环境变量 | 约束 |
| --- | --- |
| CLOUD_MAVEN_MIRROR_URL | 可选的受审 HTTPS Maven mirror，禁止用户信息、query、fragment、变量替换 |
| CLOUD_MAVEN_TRUSTED_URLS | 逗号分隔的精确 URL 信任清单，选定 mirror 必须在其中；不内置公共加速器 |
| CLOUD_MAVEN_SETTINGS_FILE | prepare 输出及部署读取的 settings.xml 绝对路径，仓库外、路径含 test、当前 owner，父700、文件600/400 |
| CLOUD_MAVEN_CONNECT_TIMEOUT_MS | 默认10000，范围1000.30000 |
| CLOUD_MAVEN_READ_TIMEOUT_MS | 默认30000，范围1000.120000 |
| CLOUD_MAVEN_PHASE_TIMEOUT_SECONDS | 每次 Maven phase 默认600秒，范围60.900，超时失败，不吞错误 |

mirror、信任清单、settings 路径必须成组显式提供。
`make cloud-maven-prepare ENV=test CLOUD=1` 生成只含固定 mirror 的私有 settings；
可重放，不接受任意 XML、凭据、proxy、profile、服务器配置或任意 Maven 参数。
设置不带 mirror 时使用基础镜像默认官方 Maven settings，但仍强制超时。
`make cloud-deploy-test` 和 `cloud-doctor` 验证 settings 与环境声明一致，再只通过
BuildKit secret `csp_maven_settings` 挂载；settings/URL 不作为镜像 ENV 或 COPY 内容。
信任清单是操作者的显式来源决策，不等于已完成网络可达或 artifact 内容验证。

Maven 3.9 强制 native transport，以 `aether.connector.connectTimeout`、
`aether.connector.requestTimeout` 设置连接及 socket 读取超时，HTTP retry 限一次。
dependency:go-offline 和 package 都使用同一受限配置，并有外层 phase 时限。
TLS 保持默认验证，不采用 insecure、不回退到不可信源、不掩盖下载失败。

两阶段共享 BuildKit repository cache，sharing=locked；cloud test 按 mirror URL
派生不同 cache scope，官方默认也独立。mirror 变化使依赖层失效，secret 内容不参与
BuildKit 缓存键的问题由公开配置 hash 解决。旧镜像成品 jar 不作 Maven 依赖缓存；
首次切换 cache mount 可能重新下载，后续失败保留缓存，禁止因此声称零下载。

云 production 拒绝 CLOUD_MAVEN_*，保持 main/tag/digest 与人工审批。
CI adapter 清除宿主遗留 CLOUD_MAVEN_*，仅映射显式 TEST_CLOUD_MAVEN_*；
独立 snippet 声明六个参数，主代理接实际 workflow，不伪造 GitHub 配置完成。

## 验证要求

Make 红绿覆盖：私有路径、精确信任、XML/URL注入、参数边界、prod拒绝，
真实 Compose BuildKit secret 与 OCI contexts 共存、CI清除旧值与映射。
真实 Maven 3.9 对本地受控 HTTP 无响应服务验证读取超时；这是 transport 行为
测试，生产配置仍只接受 HTTPS。实际 BuildKit 验证 secret 不进入输出层、缓存可复用；
测试不拉取不可信镜像、不部署 ECS、不注册 runner。
