# M2 nodes 到期与事件存活点行为补测

TASK-P-026-M2-NODES，REQ-P-026、REQ-M2-005、REQ-M2-008。
独立树 `/private/tmp/csp-m2-node-mutation`，
分支 `feature/REQ-P-026-m2-node-behavior`，主基线 `65fd87a`。
用户持续授权最小行为补测，追加文档及正常 feature push；
沿用已读 AGENTS、docs/09/10/11、ADR-0002，正常hooks、单scope、小提交。
不改 main 实现、契约、迁移、seed、共享Make或其他服务，不部署。

## 提交及行为

`6098fb70d9596034443d95aac5bfb11e37ba8ad2`：
SerialWorkflowTest新增69行、一个真实PG锁边界及其持久事件断言。
两级规则首级1分钟、后续2分钟；另有首级3分钟的未到期申请。
在独立真实数据库连接中锁住一条截止申请，expireDue通过实际
FOR UPDATE SKIP LOCKED只处理另一条到期申请并返回1。
锁定和未到期申请保持PENDING_L1，重复扫描返回0。
释放锁后直接expire(id)处理锁定申请，未来申请在自身截止处理。

每条终态核验当前节点EXPIRED、后续CANCELLED且没有激活期限，
currentLevel消失，唯一SYSTEM EXPIRED记录、唯一AUDIT和申请人NOTIFY，
M2_WORKFLOW_EVENT、业务key和UUID请求ID、发生时间及前后状态。
重复处理不增记录，无M1 writeback，不把本地持久事件称作通知已送达。

`69b899a`：SerialWorkflowTest独立新增37行。
真实事务内bookings.lock后调用expireLocked；
截止前1秒返回false、快照和记录/outbox零增量，
截止时返回true，终态再次返回false。
先通过真实HTTP转交审批人，核验原approverId、assignedApproverId、
各级timeoutMinutes和deadlineAt保持，后级7分钟不因到期被重置。

测试仅使用真实业务组件、Clock、PG事务和行锁。外部服务为HTTP基础设施
夹具，不mock WorkflowNodes、锁、规则或事件写入。
备选只断言batch计数会漏节点/事件副作用，因此同时核验持久结果。

## 单 mutation 红与原实现绿

外部runner `/private/tmp/csp-m2-node-mutant.py` 复制main源码到仓库外，
只在复制源码上应用一个存活mutation，通过Make执行外部Maven POM。
仓库 main 字节保持不变。

| 故意破坏 | 实际JUnit断言红 |
| --- | --- |
| count++改为count-- | 期望1、实际-1 |
| expireLocked移除finish | 当前节点期望EXPIRED、实际PENDING |
| record移除WorkflowEvents.record | 期望两条持久事件、实际零条 |
| expire移除executeWithoutResult | 申请期望EXPIRED、实际PENDING_L1 |
| expireLocked true改为false | 截止调用期望true、实际false |

五次均1 test、1 failure、0 errors、0 skipped。
证据目录 `/private/tmp/csp-m2-node-mutant-<name>/`：
batch-count、expire-node、event-write、single-expire，
最后一次为locked-return-run2；各有run.json、run.log、
result.json及target/surefire-reports真实XML。
locked-return首次出现AssertJ泛型推断编译错误，已修正；
编译错误未计作mutation红。

6098fb7原实现SerialWorkflowTest为6/6绿，
日志 `/private/tmp/csp-m2-node-original-green.log`。
69b899a追加后的测试类为7/7绿，0 failures/errors/skipped，
日志 `/private/tmp/csp-m2-node-final-green.log`。
rules树此前M2模块全量75/75绿，本nodes树没有重复全栈验证；
不能把该模块总数算作本nodes新增两测试后的模块统计。

## 同 mutation 完整复验

Herschel首轮 `/private/tmp/csp-core-pit-m2-nodes-first/`，
候选e151487：38变异、30 KILLED、8 SURVIVED，
78.95%，未达80%；无NO_COVERAGE/超时/运行错误。

在已提交6098fb7基线上完整复验：
**38/38 KILLED、0 SURVIVED/NO_COVERAGE/TIMED_OUT/RUN_ERROR，100%**，
processExit=0，606.72秒。
保留WorkflowNodes全部方法、原六个业务测试类、
PIT1.15.3、JUnit5 plugin1.2.1、默认算子、80门禁、
两worker、900秒预算。WorkflowNodes与e151487的Git blob完全相同。

原八存活点按method、descriptor、mutator、index精确匹配，
全部由SerialWorkflowTest.full-class杀死：

| 方法/行 | mutation index | 复验 |
| --- | --- | --- |
| expire/103 | 8 | KILLED |
| expireDue/107 | 10 | KILLED |
| expireLocked/98 | 32 | KILLED |
| expireLocked/101 | 69 | KILLED |
| lambda expireDue/112 increment | 39 | KILLED |
| lambda expireDue/112 negation | 38 | KILLED |
| lambda expireDue/113 return0 | 48 | KILLED |
| record/93 event遗漏 | 99 | KILLED |

完整证据 `/private/tmp/csp-m2-node-owner-pit-recheck/`：
run.json、summary.json、pit.log、report/mutations.xml、
report/index.html、owner-test-evidence.json、original-eight-recheck.json。
PIT报告明确对应6098fb7；69b899a是后续直接返回值/快照补强，
有独立mutation红和7绿，不冒称已重跑其完整PIT。

## 复现和限制

外部Make工具 `/private/tmp/csp-m2-node-tools.mk` 不入库：

```sh
make -f Makefile -f /private/tmp/csp-m2-node-tools.mk m2-node-red MUTANT=batch-count PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f /private/tmp/csp-m2-node-tools.mk m2-node-test PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f tests/quality/core-pit.mk core-pit PIT_STAGE=m2-nodes PIT_THREADS=2 PIT_EVIDENCE=<fresh-external-directory> PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

执行环境PATH含/opt/homebrew/bin，TMPDIR=/private/tmp，
DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock，Java17，
Maven argLine和JUnit tempdir均/private/tmp。
本树独立root npm ci仅用于正常hooks，没有动主web或共享依赖。
测试仍在既有SerialWorkflowTest，模块目标及原PIT会自动发现，
无需新增Make接线、依赖或环境变量。

本报告只证明nodes；rules另树a87e365已21/21 kill，writer由主/Herschel接线。
没有新增业务源码，本轮测试不需要业务部署。
主云v042依赖失败、仍旧7291b12，本任务未开始云E2E。
云两级/取消/真实超时执行单已准备，须新candidate确认后执行，
不能以本地Clock/PG行为验证代替真实云调度验收。
