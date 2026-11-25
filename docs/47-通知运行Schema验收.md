# 通知运行 Schema 验收

需求：REQ-X-013、REQ-D-013/016/017。日期：2026-11-25。
前置候选：`67d4f6599379565dea8b7e2f54c131ade0ba855e`，通知 v1 ErrorCode 已冻结，新接口使用独立 CurrentError。
只新增 D-notify 相关测试及独立 docs/47，不修改路由、Makefile、其他服务或已合入 SMTP/空间消费逻辑。

## 计划与提交顺序

1 `docs(docs)`：本验收计划，明确实际服务、测试身份和私有运行数据。
2 `test(d-notify)`：用真实通知 HTTP/PostgreSQL 生成独立 runtime 计划，经现有 Make schema 入口执行。
3 若真实响应不符合已冻结契约：独立记录红测，再最小契约兼容修复；不得扩大旧响应枚举或降低断言。
4 `docs(docs)`：执行证据、可合入 SHA、正式运行环境所需条件与限制。

该任务为独立运行验收，不重复 SMTP、M2 模板或空间消费业务。复用当前 schema 工具，测试计划不成为生产依赖。

备选直接用手写 JSON 验证 schema，只能证明验证器能接受样例，无法证明服务实际序列化符合契约，因此选用 Spring Boot 随机端口 + 独立 Testcontainers PostgreSQL。身份为测试 RSA/JWKS 和 current /me、服务 /authorize HTTP，验证服务原鉴权代码。

## 三个验收批次

- 成功响应：LOG 测试通知创建/幂等回放、消息读取/列表、本人 inbox、已读回执、本人偏好、尝试轨迹、模板和渠道。不使用真实邮箱、SMTP 或其他人的凭据。
- 错误响应：真实身份 401/403，非法分页 400、缺失资源 404、偏好同键异体 409；所有错误按实际状态及媒体选择契约 schema，不能计为成功业务。
- 身份依赖故障：旧接口 503 INTERNAL_ERROR、新接口 503 IDENTITY_UNAVAILABLE；错误仍合规且不产生消息、已读或偏好副作用。

运行计划必须为版本 1，case 包含精确契约路径、方法、预期状态、实际资源 ID、baseUrl 和独立 headersFile；写操作逐项 allowWrite 并使用稳定 Idempotency-Key。目录0700、文件0600，仓库外、无链接；结果不打印 token、请求/响应正文或私人值。

## 入口与验收判定

调用现有 `scripts/contracts/schema-tools.mk` 的 `contract-schema-runtime`，不改 Makefile：

```bash
CONTRACT_SCHEMA_RUNTIME_PLAN=/private/operator/notify-plan.json \
make -f Makefile -f scripts/contracts/schema-tools.mk contract-schema-runtime \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

测试生成计划将提供隔离服务的实际随机地址；正式 test/ECS 环境需要主线程指定运行提交、测试身份、仅本人测试资源和受审计划。不得将示意地址或未知 ID 当已验证值。旧/新契约必须先合入对应候选。

每批要求退出0、所有 cases 无 errors/unsupported，分别报告 successBodies/errorBodies。另用真实 HTTP 断言具体错误码与数据库不写入；schema 通过本身不证明当前权限或业务副作用。

现有工具只验证 JSON body，Header 的值域、query 参数语义、375px 页面、整栈来源及生产身份仍由对应验收负责。本任务不宣布部署或人工准出。

## 实际执行与交付

`40ab4bd`：计划先独立提交；`e06caff`：新增 RuntimeSchemaAcceptanceTest，共214行、单d-notify scope。未改契约或生产实现。首次真实执行即绿，未复现新缺陷，不伪造红测。

验收实际用本候选 Spring Boot 随机端口和 Testcontainers PostgreSQL 16；通过真实通知管理HTTP创建测试模板、LOG本人通知及待取消通知。current身份是测试RSA/JWKS和/me、/authorize HTTP；通知签名验证、安全Filter和数据库实际执行。未发邮件、未使用真实账号，不是ECS身份系统验收。

| 私有计划 | 实际case数 | successBodies | errorBodies | errors/unsupported |
| --- | --- | --- | --- | --- |
| success | 15 | 15 | 0 | 0/0 |
| errors | 10 | 0 | 10 | 0/0 |
| outage | 7 | 0 | 7 | 0/0 |

成功包含创建202、相同请求回放200、本人消息/列表/inbox、已读和重复回执、偏好GET/PUT及同键回放、attempts、channels、模板列表/详情及取消200。错误包含旧/新401、非法分页400、缺失404、本人归属/服务边界403、管理员权限不足403和偏好异体409。

身份故障批次包含旧messages读取/创建、新inbox/read、preferences读写和attempts共7个503。runtime按当前契约分别使用旧Error、新CurrentError；消息、已读、偏好回执表在故障批次前后行数一致。具体code和鉴权行为由既有ErrorCompatibilityTest继续核验，不把schema结构合规当业务授权。

首轮日志 `/private/tmp/csp-notify-runtime-schema-first.log`：JUnit1项通过，32个真实HTTP body全部合规。组合复测 `/private/tmp/csp-notify-runtime-schema-regression.log`：RuntimeSchemaAcceptanceTest + ErrorCompatibilityTest共7项通过，无Failure/Error/Skip；包含32个body和旧/新具体错误码、身份/来源拒绝、零写入证据。通知字段diff再次核验仍0 breaking/0 unsupported。未再跑SMTP或已合空间消费套件。

## 私有产物与复测

测试在系统临时目录创建真实路径的0700 `csp-notify-schema-*` 文件夹，headers、三批计划、结果均0600，无token/正文进入schema诊断。计划中的随机端口只在本次JUnit服务存活时有效，不能直接用旧计划对后来运行服务复测。headers不归档、不提交；最终证据目录只复制无凭证的结果JSON、JUnit报告和必要日志。

证据：`/private/tmp/csp-notify-runtime-schema-evidence/`。私有计划是可审阅的执行产物，测试退出后服务和独立PG结束；当前测试凭据不适用于正式环境。

```bash
PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp \
DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock \
CSP_SCHEMA_PYTHON=/private/tmp/csp-workflow-tools/bin/python \
make test MVN='./mvnw -pl services/d-notify -Dtest=RuntimeSchemaAcceptanceTest,ErrorCompatibilityTest -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'
```

`CSP_SCHEMA_PYTHON`指定已有PyYAML解释器，默认python3；不执行安装。测试内部使用现有Make+schema-tools.mk，不修改共享Makefile。需要主线程决定是否将此类加入正式CI入口；现有make test默认包含该Test，但运行环境需提供可用PyYAML解释器。

主线程合入兼容主体 `67d4f65` 后可增量合 `40ab4bd`、`e06caff` 和最终docs提交。正式test/ECS运行schema计划仍需运行版本与契约一致、受限测试用户/注册服务headers、本人专用测试资源及明确预期状态；没有这些条件不执行真实写入。部署、真实身份、375px及人工准出未执行。

最终通知全量复测120项通过，0Failure/0Error/0Skip，日志 `/private/tmp/csp-notify-runtime-schema-full.log`；包含新运行schema验收。全量测试按既有Make运行，未编辑SMTP或消费实现。最终伪测试、跨库、提交检查通过；需求追踪有既有覆盖警告。未重跑整栈verify消除此前旧dev404，不宣称整栈通过。

全量退出阶段Surefire报告fork JVM在System.exit后30秒仍未结束并强制清理；最终Maven BUILD SUCCESS，测试断言120项仍全绿。定向组合7项正常结束。该退出清理现象未定位，不能称全量进程退出完全正常；保留日志供主线程核查，不以此跳过测试。
