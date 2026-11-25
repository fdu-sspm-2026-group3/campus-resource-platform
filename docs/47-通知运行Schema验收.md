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
