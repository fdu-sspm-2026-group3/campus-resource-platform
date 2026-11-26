# M2 真实 HTTP 审批联调

TASK-X-011-APPROVAL-E2E，REQ-X-011、REQ-M2-003/005/007/009。
基线 5ffc952，工作树 /private/tmp/csp-approval-e2e，
分支 feature/REQ-X-011-approval-e2e。用户于 2026-11-25 授权持续实施，
逐块红测试、实现、文档提交，正常钩子、单 scope、有效变更不超过400行。
沿用已阅读 AGENTS、docs/09/10/11、ADR-0002；不重复要求块确认。

仅写 tests/e2e/workflow_http.py、tests/e2e 新测试/mk、本 docs/56-*。
不改服务、契约、Makefile、基础设施或其他代理写集，不 push/deploy/派代理。
主线程负责整合后全仓 verify、云账号、真实云运行和故障/重启。
当前工具没有 send_input，通过本文件及会话同步。

## 预先提交序列与选择

1 docs：登记任务、边界与已知接线风险。
2 test(repo)：受限账号、云端点及旧批准撤销语义红测试。
3 feat(repo)：真实身份预检、可配置端点、旧取消链修正。
4 test(repo)：多级匹配/快照、取消链、durable claim 冲突红测试。
5 feat(repo)：公开 HTTP 场景编排，分别小块提交。
6 test(repo)：通知 inbox、集中审计、真实超时红测试。
7 feat(repo)：异步事件对账及可选真实等待，分别小块提交。
8 docs：真实红绿统计、候选 SHA、运行配置与未运行项。

采用 Python 标准库 loopback HTTP server 验证脚本请求、断言和编排；
服务验收仅来自独立运行的真实 HTTP suite。备选直接 mock Workflow.call
容易绕过 URL、认证和 HTTP 状态断言，因此不采用。没有数据库或契约变更。
本地脚本测试通过不能代替云上 M1/M2/D-* 的行为验收。

## 待主线程协调

- 当前 M2 ApprovalRuleSelector 在存在规则时强制读取 room.type，缺失即503，
  ANY 规则也无法运行。首选 D-space 提供方和 consumer 返回真实类型。
  最小兼容备选：仅 ANY 类型规则可在缺字段时参与匹配，精确类型规则仍需
  真实字段并失败关闭；不要填造 CLASSROOM。该服务修正超出本任务写集。
  legacy 教室流程可临时运行旧单级场景，但不能据此宣称多级通过。
- 通知确认缺陷已在用户紧急授权的原M2树按真实契约修复bd0b0d8，
  红测试77769cf，65项绿；不改D-notify。主已整合，E2E不重复实现。
- 账号文件追加 approver1/approver2（username/password），账号彼此不同且
  不同于 admin/student/maintainer；普通审批人须当前 ROOM_BOOKING_APPROVE，
  不具备 IDENTITY_MANAGE。文件沿用外部目录0700、文件0600/0400及禁止symlink。
- M2 服务调用通知、审计、subject授权及 M1 仍使用 M2_SERVICE_TOKEN，
  发行权限和环境注入由主线程负责。

## 已交付与验证

源码候选487ee46，19项脚本测试全部通过，
/private/tmp/csp-approval-script-green6log。完整状态化socket编排d5c3ba2
覆盖规则选择、两级approval/cancellation、拒绝保留占用、M3来源叠加、
真实HTTP座位预约与取消、M1 durable409重放、M2终审冲突、inbox与audit。
这些是客户端测试；夹具不替代真实Java/PG和云上业务验收。
主M2候选88da28b：v2完整业务+v1准确兼容、70项Java绿、11项网页绿，
旧v1域字段diff breaking=[]、unsupported=[]。E2E全部消费v2，拒绝旧v1。

| 阶段 | 实际红结果/提交 | 绿实现 |
| --- | --- | --- |
| 端点/审批人/旧撤销 | 9269e97，5项2失败3缺方法错误 | 0c1e5b1 |
| 多级与claim | 7ded8d5，9项5绿4缺方法错误 | f25a9a2 |
| inbox/audit/期限 | 38c5c65，14项9绿5缺方法错误 | a392424 |
| 真实负预检/null/v2 | eeeb223及v2红，17项14绿3失败 | 327e668 |
| 阻断历史分页 | 19项18绿1失败 | 487ee46 |

当前会话没有E2E_ACTORS_FILE，不读取或猜找主线程秘密文件。
云HTTP、真实elapsed timeout、fault/restart、全仓verify尚未执行。
主已报告Java804绿；makeverify旧dev契约探测失败，不能称全仓通过。
本任务仅Python脚本，没有新前端修改，不重复执行M2网页UCG。

## 主线程运行配置

E2E_ACTORS_FILE指向已有受限JSON；目录0700、文件0600/0400、外部真实路径。
只追加字段不记录真实值。最小结构（下列全部为占位，不能直接当凭据运行）：

```json
{
  "roomId": 7,
  "admin": {"username": "<actual>", "password": "<private>"},
  "student": {"username": "<actual>", "password": "<private>"},
  "maintainer": {"username": "<actual>", "password": "<private>"},
  "approver1": {"username": "<actual>", "password": "<private>"},
  "approver2": {"username": "<actual>", "password": "<private>"},
  "m2TokenFile": "<absolute-private-json>",
  "m3TokenFile": "<absolute-private-json>",
  "waitSeconds": 180,
  "pollSeconds": 1,
  "baseUrls": {
    "identity": "https://<test-host>/api/d/identity/v1",
    "space": "https://<test-host>/api/d/space/v2/consumer",
    "notify": "https://<test-host>/api/d/notify/v1",
    "m1": "https://<test-host>/api/m1/v1",
    "m2": "https://<test-host>/api/m2/v2",
    "m3": "https://<test-host>/api/m3/v1"
  }
}
```

TokenFile结构为environment=test、service=m2-room或m3-ticket、accessToken。
默认space为localhost:28085/api/d/space/v2/consumer，显式space也只接受
该精确路径；原v1无type，不可用作多级匹配输入。其他默认为localhost测试端口；
远端仅HTTPS，禁止URL凭据/query/fragment、
禁止Bearer重定向。admin须当前IDENTITY_MANAGE、AUDIT_READ、NOTIFY_ADMIN
及原M2/M3能力；approver1/2当前ROOM_BOOKING_APPROVE且无IDENTITY_MANAGE。
两普通审批人和三个基础用户必须各不相同，ID通过真实/me取得。
M2_SERVICE_TOKEN须当前注册主体、AUDIT_SUBMIT、IDENTITY_AUTHORIZE_ANY及M1能力；
D-notify服务授权使用AUDIT_SUBMIT，不猜造AUDIT_WRITE。

通过已授权的新mk运行，不改主Makefile：

```sh
make -f Makefile -f tests/e2e/approval-tools.mk test-approval-script PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f tests/e2e/approval-tools.mk e2e-approval ENV=test PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f tests/e2e/approval-tools.mk e2e-approval-timeout ENV=test PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f tests/e2e/approval-tools.mk check-approval-commits
```

approval使用两个未来真实开放且空闲的一小时时段；精确room.type来自D-space，
配置高priority非匹配规则、歧义和duration下界，再匹配精确规则和ANY。
配置后改规则验证原approver/timeout/version快照，两人顺序处理。
取消拒绝保留M2占用；第二次取消完整通过，只移除M2来源，M3仍阻断。
conflict先创建真实座位预约产生负claim，取消座位后同key/body原409稳定；
M2终审复用原body/key并SYSTEM SYNC_FAILED，无block。
通知用时间线ID精确bizKey查SENT，再查本人inbox，读取幂等与无关人隔离；
audit逐记录核对真实状态、主体、UUID，最后补偿查询不得残留PENDING/DEAD。

timeout为独立显式目标，配置两级每级1分钟；查询真实deadline并等待scheduler，
普通超时无占用，取消超时回APPROVED保留占用，随后正常取消释放清理。
不改DB、不改Clock、不造到期行。通知/audit异步轮询waitSeconds可选1–600。
脚本写审批规则属于全局配置，只能在独占隔离test运行；结束finally恢复原rules，
legacy教室flow按原脚本配置admin保留。失败时业务历史和未完成占用留作诊断，
主负责fault/restart及人工清理，不自动改库。

## 真实 M2 响应 schema 验证

后端实际Spring随机端口/Testcontainers PG采集测试ResponseSchemaEvidenceTest，
候选4467d45/9db1fac；原始响应写仓库外0600文件，
M2_RESPONSE_SCHEMA_EVIDENCE=/private/tmp/csp-m2-response-schema-evidence.json。
外部身份/JWKS/M1为HTTP基础设施夹具，响应body来自实际M2控制器和PG内核，
不把状态化Python HTTP夹具响应当作服务输出。37响应、31成功体/6错误体，
涵盖全部v2操作和v1旧取消/状态/时间线兼容输出。
管理DEAD响应仅采集测试在自己的PG内设测试状态；真实云脚本不改库。

535db74新增test_m2_response_schema.py，使用主线程现有
scripts/contracts/document.py、runtime.py、validation.py，不改schema规则。
明确三输入，缺输入失败、不静默跳过；逐实际HTTP状态选响应schema，
未声明状态、unsupported字段、错误body均不能假绿。
实际验证37/37通过，日志/private/tmp/csp-m2-response-schema-validate-full.log；
后端HTTP日志/private/tmp/csp-m2-response-schema-http-full.log。

```sh
make test MVN='./mvnw -pl services/m2-room -Dtest=ResponseSchemaEvidenceTest -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'
make -f Makefile -f tests/e2e/approval-tools.mk test-m2-response-schema PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

采集命令需通过环境注入M2_RESPONSE_SCHEMA_EVIDENCE；
schema目标另需M2_SCHEMA_CHECKER_DIR指向主scripts/contracts，
M2_SCHEMA_CONTRACT_DIR指向整合后的contracts；两树路径可不同。
Docker环境沿用DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock，
TMPDIR=/private/tmp、PATH含/opt/homebrew/bin。无需新增依赖或安装共享node_modules。
该验证是本地实际服务响应schema，云上角色/凭据及调度验收仍待主线程运行。

空间接线增量：b5ab3a2红21项19绿2失败 → 2354e24夹具对齐 →
9b674de实现。21项全绿，/private/tmp/csp-approval-space-green.log。
完整socket从consumer HTTP获取type，开放窗口也使用consumer真实前缀，
response带roomId/date/available/windows/exceptionReason；不直接填造type。
本次仅E2E脚本与测试，不改M2内部consumer调用、actors文件或云接线。
