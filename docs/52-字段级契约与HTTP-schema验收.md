# 字段级契约与 HTTP body 验收

任务 REQ-X-013、REQ-P-013；2026-11-25 用户持续授权，不逐块等待。
基线 `8aded38b38857db5b3e7c9059e295e2b7d88bb2c`，worktree
`/private/tmp/csp-closeout-contract-schema`，
分支 `feature/REQ-X-013-contract-schema`。
只新增 `scripts/contracts/`、`tests/contracts/`、本 docs52 文件，
不改业务服务、原 contracts、Makefile、check-contract.sh 或原 smoke runner。
AGENTS、docs09/10/11 沿用上一任务完整读取规则，本基线 AGENTS 已复核无差异。

用户事先收到方案与依赖选择：复用 tests/infra/requirements.txt 登记的 PyYAML
解析 YAML，标准库实现受限
Schema 验证、Git diff 和 HTTP。无需新依赖，不安装完整 JSON Schema 库。
备选是引入 jsonschema/openapi-diff；当前环境只有 PyYAML，
采用可明确报告边界的实现，未来可用成熟验证器替换。
预期序列为独立 test(ci) 红测 → feat/fix(ci) → docs(docs)，每提交总变更≤400行，
正常 commit-msg hooks。实际追加边界均先红测再修复，没有事后拆分。

## 静态 diff

入口 `scripts/contracts/check.py diff`：

- `--old 文件 --new 文件`：独立比较两份 OpenAPI 3.1 YAML。
- `--base ref`：以该 ref 与 HEAD 的 merge-base 为旧版本，比较当前工作区，
  包含已提交和未提交的 tracked 修改。无效 ref 退出2，不退回猜测基线。
  未追踪的新文件不在 Git diff 范围；新增契约不构成旧契约破坏。
  比较分支共同祖先，避免移动的主分支新增接口误报为本分支删除。
- 遍历实际路径/方法、路径级和操作级参数、requestBody、每个响应状态/media，
  及响应 header Schema；递归解析本地 JSON Pointer `$ref`、数组和组合。
  `$ref` Schema 兄弟约束按 allOf，不覆盖旧约束。
- 删除字段、路径、方法、参数、响应状态、media 或响应头报不兼容。
  既有必填变化、类型变化（含 null 联合类型域变化）报不兼容。
  type 数组纯重排兼容；新增普通 optional 字段兼容。
  新增 required 字段按严格策略报不兼容，包括响应新增必填。
- enum 收窄按本任务严格规则在请求/响应均报不兼容。
  enum 扩展：请求接受范围扩大兼容，响应可能产生旧客户端未知值不兼容。
  请求边界收紧、响应边界放宽报不兼容；格式/pattern 改变保守报不兼容。
  readOnly/writeOnly 按方向裁剪，跨 allOf 的 required 不因属性位于其他分支被丢弃。
- 复杂组合新增/删除分支、条件结构变化、未知关键字或不支持引用返回
  unsupported/退出2。description、example、默认值等文档注释不比较；
  真实 properties/const 对象内名为 description 的数据仍比较。

结果 JSON 中 `breaking`、`unsupported` 分列，附方向、位置、规则及文件。
退出0 = 本次范围内未发现破坏且无未知项；退出1 = 检出破坏；
退出2 = 无法完成/未知约束。`files=[]` 表示分支未改契约，不等于全量兼容性证明。
不支持全 JSON Schema 的集合包含证明；组合顺序改变同时改分支可能保守误报。
不比较安全方案、服务器地址、operationId、描述中的自然语言业务语义或默认值行为。
版本号改变不会豁免删除旧 v1：应保留旧端点，另加 v2。

## HTTP runtime

入口 `scripts/contracts/check.py runtime`，仅设置
`CONTRACT_SCHEMA_RUNTIME_PLAN` 后执行。计划是仓库外已有0700目录中的
0600/0400文件，拒绝符号链接、硬链接、仓库祖先和错误所有者。
计划/HTTP body、Header 值不进入结果或异常输出。
凭证通过可选 `headersFile`（相同受限文件规则）加载，不通过命令行。
真实服务调用由主线程准备测试账号、数据和受审计划，本工具不会自动发行账号或部署。

以下是**无真实凭证**的计划结构示意，保存成受限 JSON 后使用 Make 入口：

```json
{
  "version": 1,
  "cases": [
    {
      "id": "room-statistics",
      "contract": "/absolute/repo/contracts/m1-seat.v1.yaml",
      "path": "/statistics/rooms",
      "method": "GET",
      "baseUrl": "http://127.0.0.1:28081/api/m1/v1",
      "query": {"from": "2026-11-25", "to": "2026-11-26"},
      "headersFile": "/private/operator/headers.json",
      "expectStatus": [200]
    },
    {
      "id": "missing-seat",
      "contract": "/absolute/repo/contracts/m1-seat.v1.yaml",
      "path": "/seat-states/{seatId}/history",
      "pathParams": {"seatId": 999999},
      "method": "GET",
      "baseUrl": "http://127.0.0.1:28081/api/m1/v1",
      "headersFile": "/private/operator/headers.json",
      "expectStatus": [404]
    }
  ]
}
```

两项均使用当前契约登记路径；第二项需追溯权限与确实不存在的座位编号。
计划中的示意日期、编号和文件路径需由主线程根据隔离测试环境替换。
路径与方法必须精确匹配契约，query/路径占位参数由计划显式提供，
baseUrl 以服务 API 前缀结尾。HTTPS 或 HTTP loopback；不跟随重定向，不自动重试。
每次请求5秒超时，响应/body上限1MiB，计划最多200项，不提供无限监听。
写请求必须逐项 `allowWrite: true`，Header 中有非空 `Idempotency-Key`。
JSON请求体先按请求方向Schema验证，非法/未知体不发送；计划body字段为真实JSON。

按实际响应状态选择 exact status、`NXX` 或 `default`，不把 expectStatus替代契约登记。
实际状态必须也在 expectStatus 中。200/201等成功和4xx/5xx错误均验证其真实 JSON。
JSON拒绝重复键、NaN、Infinity、非有限指数数。Content-Type必须匹配契约；
目前body仅支持application/json和+json。缺Schema和未知Schema是未验证，
合法空体只对204/304/HEAD且契约声明无body计为noBodyResponses。
JSON正常且符合Schema时按2xx计successBodies、其他计errorBodies。
401/403错误Schema有效只增加errorBodies，**不会验证业务成功、当前授权或资源归属**。
动态additionalProperties键只输出通用`<additional>`位置，避免把业务数据当诊断路径。

## Schema 支持边界

支持本地非递归 `$ref`；object/array/string/integer/number/boolean/null与type数组；
properties/required/items、additionalProperties布尔或Schema；enum/const；
allOf/anyOf/oneOf/not/if/then/else；数值最小最大及exclusive、长度/数量、
uniqueItems、pattern；readOnly/writeOnly请求响应方向。
现有六契约90操作、584媒体请求/响应定义均展开并通过支持范围扫描。

格式校验为项目子集：date、带时区date-time（不支持闰秒）、
规范UUID、int32/int64范围、简化email、带scheme URI；password仅为注释。
pattern使用Python regex，非完整ECMAScript正则语义。URI/email不是RFC全验证。
不支持外部或递归引用、dynamicRef、contains、prefixItems、
unevaluatedProperties、完整contentEncoding等关键字；未知约束非零，不忽略。
Schema结构审计涵盖本仓使用形式，不是完整OpenAPI/JSON Schema metaschema校验。
运行时不验证Header值Schema、query序列化/body之外的输入、上游副作用、跨字段自然语言、
或按x-error-codes限定某HTTP状态只能使用哪些业务错误码。
参数/Header完整运行时验证可由后续成熟OpenAPI验证库承担。

## Make 和 CI 接线

主线程在共享 Makefile **仅需 include**：

```make
include scripts/contracts/schema-tools.mk
```

该mk扩展 `check-contract: contract-schema-diff`。
当且仅当非空 `CONTRACT_SCHEMA_RUNTIME_PLAN`，扩展 `ct: contract-schema-runtime`，
保留原运行时路由探测。无需改共同runner。
独立suite：

```sh
PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp \
make -f scripts/contracts/schema-tools.mk contract-schema-suite \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  CONTRACT_SCHEMA_BASE=8aded38
```

独立runtime（主线程先准备受限计划）：

```sh
CONTRACT_SCHEMA_RUNTIME_PLAN=/private/operator/runtime-plan.json \
make -f scripts/contracts/schema-tools.mk contract-schema-runtime \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

CI需提供已有PyYAML（当前 requirements 文件已登记），
默认`CONTRACT_SCHEMA_PYTHON`沿用`PYTHON`或python3，可显式覆盖。
静态diff无需Docker；runtime不会起容器，也不会替代原e2e业务链。

## 真实 red/green 与验证

| 提交序列 | 实际结果 |
|---|---|
| fac4d15 → 3247528 | diff7项红（CLI不存在）→7绿 |
| f28d2e1 → e71ac25 | HTTP7项红（无runtime命令）→共14绿 |
| 322324e → b656ef9 → 0c255f9 | 边界3失败；旧输出27含7项重复发现，修正测试导入后共20绿 |
| 0aa07c9 → 373d391 | 新6项中5失败→共26绿 |
| 380c889 → 89a9349 | 新6项中1失败（无schema类别）→共32绿 |
| 0861bec → fd83828 | 大整数浮点转换1错误→共33绿 |

380c889正文把非法Header名检查也写作已复现错误，实际该项当时通过；
89a9349正文已更正，Header语法预检属于额外加固。
所有HTTP行为测试使用真实本地socket与未替换生产解析器/验证器，
服务端为基础设施夹具；不称真实六服务业务验收。
基线8aded38包含主线程尚待修复的SeatViolationNotifier红测，
本任务不改服务、不声称该基线全仓Java verify通过。
尚需主线程合入、Make/CI include、真实服务runtime计划和人工准出。

最终独立suite已通过33项，日志 `/private/tmp/csp-schema-suite-final.log`；
当前分支未修改原契约，Git静态结果files为空，静态行为由两文件fixture测试验证。
另以受限无凭证计划对现有test身份服务进行了真实只读验收：
`GET /.well-known/jwks.json` 200 Schema通过、`GET /me` 401错误Schema通过，
实际结果successBodies=1/errorBodies=1，日志 `/private/tmp/csp-schema-real-readonly.log`。
不读取真实账号或发送业务写操作，没有伪造六服务runtime完成。
未推送或部署；没有新的Go/前端源码，本任务不触发UCG。
既有make check首轮未传Docker socket失败，指定DOCKER_HOST后生产/身份工具门禁通过；
随后共用旧依赖目录被移走导致Vue模块缺失，改用主线程当前依赖链接再验证既有网页。
上述准备只改本地忽略的链接，不提交共享文件或修改既有断言。

## runtime 环境与 D-space v2 地址增量

主线程报告 `make verify ENV=test` 的 ct仍探测dev：check-contract.sh未将ENV传给smoke；
smoke固定前缀还将 `/v2/consumer/*` 拼成 `/api/d/space/v1/v2/*`。
主线程当前D-space新契约已为13个v2路径设置path-level
`servers: [{url: '/api/d/space'}]`，本增量不修改冻结契约和旧v1路径。

`213ce45` 新3项真实Make/check/smoke红测 → `b7f1463`旧夹具依赖补全 →
`4e3f938`修复，契约suite36项、原解析器7项和smoke分类3项全部通过。
检查器显式传入 `${ENV:-dev}`；smoke参数优先于ENV、缺省dev，未知环境立即失败。
新增 `scripts/contracts/smoke_targets.py`按operation→path→root服务器优先级，
以选定环境origin解析相对URL，根多服务器按origin或环境说明选择；
无法唯一选定则失败，不猜v1/v2前缀。旧无servers骨架测试才使用既有服务fallback。
已有PyYAML解释器沿用CONTRACT_SCHEMA_PYTHON/PYTHON。

已只读核验主线程契约28个D-space操作（16个v2）无 `/v1/v2/`：
v1 rooms为 `http://localhost:28085/api/d/space/v1/rooms`，
v2 consumer rooms为 `http://localhost:28085/api/d/space/v2/consumer/rooms`。
首次核验误猜v2操作20个的临时断言失败，实际是16，非实现失败，未改变测试或契约。
整栈ct与业务准出由主线程使用当前完整契约运行；
本worktree仍为旧契约基线，不冒充已完成整栈验收。
