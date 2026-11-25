# REQ-X-013 多版本探测、私有读计划与门禁交付

2026-11-25，沿用用户持续授权。工作分支
`feature/REQ-X-013-contract-schema`，准备基线f03c225，随后自动无冲突合入
主4c0d150以读取真实M2 v2契约。未编辑共享Makefile/CI、业务服务或原契约；
原smoke为用户后来明确授权的独占写集。不推送、不部署、不改数据库。
工具输入约定见[52-runtime-plan-contract.md](52-runtime-plan-contract.md)。

## 提交与真实红绿

| 提交 | 实际证据 |
| --- | --- |
| 4b8e9f3 | 先登记工具输入、输出、验收及候选接线边界 |
| f74bcd1 → 56293e9 | 计划7项2失败（入口缺失）→原7项绿 |
| ab4d931 → ee08a1d | 接线5项4失败1错误（入口和片段缺失）→原5项绿 |
| ca7bacc → 4b247b3 | Make全局coverage污染：probe返回1→unset，6项绿 |
| 332aa8d → b37858a | raw runtime错误单批被误拒→7项绿；include gate全套50绿 |
| 9d189d8 | 多版本smoke与M2 v2计划约定先提交 |
| 35684c6 → 717222b | 真实curl/socket4失败、计划8项2失败→4+8绿 |

ee08a1d首轮完整48项出现6项失败，原因是全局export覆盖变量污染原单响应
工具测试，不能用当时5项定向绿替代全套。最终b37858a只对
`ct`、`contract-schema-acceptance`设置目标级覆盖变量。
单独`contract-schema-runtime`保持原分类，可用于Notify成功、错误、故障三批
验收。主线程曾把50项写成48项的提交正文由主交付记录更正；本记录按实际日志：
本增量末完整55项，全绿。

## Make与CI接线

主线程已include `scripts/contracts/gate.mk` 并统一接CI，本代理没有再改CI。
gate内部include原schema-tools.mk；外部不必重复include。
`check-contract`增加字段diff，`ct`仅在显式plan非空时增加HTTP schema，
此时成功与错误body都必须存在且合规。原smoke仍独立运行。
生产fixture已整目录复制scripts，schema无需额外复制项。

CI片段在`scripts/contracts/candidates/ci-steps.yaml`，仅供审阅，不是新workflow。
主build作业Maven前必须提供现有PyYAML依赖，因
RuntimeSchemaAcceptanceTest已经默认执行32个真实通知响应。
contract作业同样需要Python、tests/infra/requirements.txt和完整Git历史；
静态失败不能continue-on-error。未运行远端CI，不把片段测试称CI完成。

完整候选验收：

```sh
PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp \
make -f scripts/contracts/gate.mk contract-schema-suite \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python CONTRACT_SCHEMA_BASE=origin/main
```

日志`/private/tmp/csp-schema-multiversion-suite.log`：55项OK；
字段diff breaking=[]、unsupported=[]，files非空，确实比较了分支契约。
原parser8项、原鉴权分类3项绿，日志
`/private/tmp/csp-schema-versions-old-parser.log`。
主464e406的独立复核同样0/0，日志`/private/tmp/csp-schema-latest-main-diff.log`。
静态工具仍不证明自然语言语义、任意正则集合包含或完整JSON Schema兼容。
M2 v1 pattern原样恢复、扩展状态放独立v2，本轮没有改enum/pattern门禁。

## 多版本smoke

同服务遍历数字版本文件并逐文件选择operation/path/root server；
所有版本操作聚合后，每服务只探测一次health。
v1无server的旧骨架夹具保留fallback；v2无server失败，不猜v1前缀。
保留原AWK定位形式，旧parser实际执行相同生产程序。
401/403仍计未验证，STRICT下失败，不计业务通过。
旧pending键仍service，v2键service.v2，防止相同path互相掩盖。

本机旧test实际`make ct ENV=test`已探测133操作，包含M2 v2；
结果失败：Notify inbox及preferences GET/PUT共3接口404，
46项鉴权或非预期状态未验证。日志
`/private/tmp/csp-schema-multiversion-test-smoke.log`。
这不是整栈验收通过；无凭证smoke无法替代成功业务HTTP验证。

## 私有计划与实际只读HTTP

计划生成器仅接受明确test、受限Header引用与六服务origins，
输出新0600文件，拒绝覆盖和不安全路径，无登录、部署或业务写动作。
分页取真实契约，包含六服务200/401、公共JWKS、
D-space v2 consumer200、M2独立v2 list200/401，共16项。

```sh
PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp \
make contract-schema-plan ENV=test PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  CONTRACT_SCHEMA_PLAN_SOURCE=/private/operator/source.json \
  CONTRACT_SCHEMA_PLAN_OUTPUT=/private/operator/new-plan.json

PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp \
CONTRACT_SCHEMA_RUNTIME_PLAN=/private/operator/new-plan.json \
make contract-schema-acceptance ENV=test PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

本次实际受限计划`/private/tmp/csp-schema-test-acceptance/plan.json`，
Header/source均在同0700目录，0600；不提交、不上传凭证。
既有学生test账号由临时Make准备层登录，首轮漏传必需Idempotency-Key返回400，
修正后生成16项。生成器本身没有账号登录或发行能力。

实际结果`/private/tmp/csp-schema-test-readonly.log`：
successBodies=7、errorBodies=6，3项未验证，Make非零。

| case | 实际状态 | 失败依据 |
| --- | --- | --- |
| d-notify-unauthenticated | 200 | 预期401 |
| d-space-v2-success | 403 | 预期200，读操作未声明403 |
| m2-room-v2-success | 404 | 预期200，list未声明404 |

六服务actuator/info均报告旧fbbf309b46d58ee058d12f8e4a563d2031d6a31d，
因此本次不能作为主当前源码的运行准出。M2匿名v2收到401只是安全层拒绝，
不能据此证明v2 handler存在。其余13项只证明对应body的受限schema合规，
不证明归属、权限语义、历史记录完整性或跨模块副作用。
当前HEAD的真实32个Notify响应由owner的Maven验收负责；
主full it、云端运行升级、远端CI和人工准出仍由主线程分别报告。
