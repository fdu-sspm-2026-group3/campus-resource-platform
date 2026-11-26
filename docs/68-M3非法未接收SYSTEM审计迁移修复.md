# M3 非法未接收 SYSTEM 审计迁移修复

2026-11-26；REQ-M3-009。工作树 `/private/tmp/csp-m3-audit-persisted-time`，
分支 `feature/REQ-M3-009-audit-persisted-time`。用户明确授权修复原缺失必填
actorId 的非法未接收审计，先契约例外、真实迁移红测、新V迁移、再本报告。

## 原因与受限修复

旧 SYSTEM 快照被通用 NON_NULL 策略省略 `actorId:null`，identity拒收。
新事件修复见 docs/66，但dispatcher读取固定历史payload，单纯retry不会修复旧事件。
管理 `/audit-outbox/{id}:retry` 的原eventId/requestId/payload不变承诺继续有效。
`ad6ebe2` 明确仅部署迁移允许以下非法未接收快照修复，不开放payload编辑入口。

`15f9424` 新增34行 `V9__repair_unreceived_system_audit_actor.sql`：
仅 PENDING/DEAD、JSON object且完全缺actorId，匹配本地持久
source=SYSTEM / operator_id=null / action=ESCALATE 流转；
eventId、service、resourceType、resourceId、action、actorType及前后状态全部匹配，
且requestId/occurredAt为非空字符串时，补入 `actorId:null`。
同时generation增加1、status=PENDING、attempts=0、next_retry_at/updated_at=迁移时间。
last_error保留原诊断。旧worker的原generation无法覆盖修复后的行。

原eventId/requestId/occurredAt和其他JSON语义完整保留，不生成新事件。
JSONB不承诺原始字节顺序；此处不重新序列化或重算历史时间。
旧纳秒 occurredAt 仍保留，不把历史时间修复混入本例外。
SENT、USER、错配、已有actorId（包括错误值）和无本地流转均不改写。
未编辑任何已合V/R迁移，无手改云库，无新权限或业务API。

## 真实红绿与交付

`e535a60` 新增138行 `SystemAuditActorMigrationTest`。
Testcontainers PostgreSQL16，Flyway实际初始化V8夹具后升级：
3 tests、2 failures、0 errors/skipped；PENDING与DEAD均在
“升级后actorId必填字段仍缺失”的业务断言失败，不是缺资源或语法错误。
排除快照测试在红阶段也通过。

新增V9后，原3项不修改全绿，Maven exit0、BUILD SUCCESS、4.430秒，
2026-11-26 10:09:13结束。覆盖15类排除快照保持全行不变、
合法快照只增加actorId、旧claim finish不能标SENT、
SQL再次直接执行保持全行不变、事件与流转均不增加。
未并行运行full M3或全仓verify，主当前模块IT负责整合验证。

```sh
make -f /private/tmp/csp-m3-v044-acceptance/development.mk \
  m3-audit-green M3_DEV_TEST=SystemAuditActorMigrationTest
```

私有证据 `/private/tmp/csp-m3-v044-acceptance/actor-migration-red.log`、
`actor-migration-green.log`、`actor-migration-contract.log`。
正常Husky提交；Java/SQL不触发本轮UCG Go/前端范围。
合入需依序带契约ad6ebe2、测试e535a60、迁移15f9424和本docs提交；
receipt独立修复60589b8、docs/67对应c6b7daa。

## 新运行最小验收

当前没有云写操作或部署。等待主固定v045 runtime并明确串行窗口：
先只读旧ticket4原eventId `m3-ticket:transition:19/21` 是否自然到达，
核对仍为原事件及原requestId/occurredAt；不得要求这两条历史时间变成微秒。
再独立新资源验证短自然SYSTEM升级携带actorId:null，
中央审计 occurredAt 与持久timeline精确相等，无Fraction截断或容差。
新receipt首次/重放精确一致同时核对。沿用runner/deploy.lock和恢复协议，
总预算约3分钟，超时保留具体缺项后恢复退出，不重复整小时链。
本地3项绿不代表云旧19/21已收件；自然补投验收仍待明确执行窗口。
