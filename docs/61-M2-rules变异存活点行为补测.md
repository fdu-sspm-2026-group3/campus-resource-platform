# M2 rules 四存活点行为补测

TASK-P-026-M2-RULES，REQ-P-026、REQ-M2-003、REQ-M2-005。
独立树 `/private/tmp/csp-m2-rule-mutation`，
分支 `feature/REQ-P-026-m2-rule-behavior`，主基线 `65fd87a`。
用户持续授权测试收尾，沿用已读 AGENTS、docs/09/10/11 和 ADR-0002；
正常 hooks、单 scope、不超过400行，不更改业务实现或门禁。
本任务先四个 mutation 实际红、原实现绿，再 test 提交和同配置 PIT 复验；
用户于2026-11-26追加授权本交付文档和对应 feature 正常推送。

## 已交付候选

测试提交 `5c963477bfcdb2b3c515fbb0fbb31b444cfef308`。
只在 `ApprovalRulesTest.java` 新增62行，包含四个有意义的测试：

- timeout 为1和525600时，真实 PG legacy flow 仍可选取，保留审批人和时长。
- 真实 v2 HTTP 保存八级规则、提交和读详情，核验完整连续节点、
  每级审批人及 timeout、首级激活期限、后续未激活、持久节点和回执数量。
- 隔离 PG 内历史节点软删除造成 `[1,3]` 断档时拒绝提交；
  申请、审批节点、业务记录、回执及两类 outbox 均无新增。

不 mock 被测选择器、业务流程或数据库。相比只测试配置校验，实际提交
和持久快照能发现读取规则后的上限、排序及连续性错误。

## 四个 mutation 真实红

基于 Herschel `57b664d` 的完整首轮报告：
`/private/tmp/csp-core-pit-m2-rule-first/report/mutations.xml`。
首轮21变异、17 KILLED、4 SURVIVED，80.95%。

外部 runner `/private/tmp/csp-m2-rule-mutant.py` 复制本树 main 源码到仓库外，
用外部 Maven POM 跑真实测试；原仓库 main 字节保持不变。
每次只改下表一个条件，不能把准备、编译或环境错误算成 mutation 红。

| 原存活点 | 单次故意破坏 | 实际断言红 |
| --- | --- | --- |
| constructor boundary index20 | timeout `<1` 改为 `<=1` | 合法1分钟抛 IllegalArgumentException |
| constructor boundary index23 | timeout `>525600` 改为 `>=525600` | 合法上限抛 IllegalArgumentException |
| select boundary index183 | 节点数 `>8` 改为 `>=8` | 八级合法提交期望201、实际409 |
| select negation index198 | level `!=i+1` 改为 `==i+1` | 连续合法链提交期望201、实际409 |

四次 JUnit 均为1 test、1 failure、0 errors、0 skipped。
原始证据分别在 `/private/tmp/csp-m2-rule-mutant-<name>-run2/`，
name 为 legacy-min、legacy-max、eight-nodes、level-gap；
各有 run.json、run.log、result.json 和 target/surefire-reports 的真实 XML。
第一轮外部 POM 路径准备失败已保留，未计作测试红；
修正外部 relativePath 后才产生上述有效结果。

## 原实现及 PIT 复验

原实现 `ApprovalRulesTest` 8/8绿，0 failures/errors/skipped，
日志 `/private/tmp/csp-m2-rule-original-green.log`。
M2 模块全量75/75绿，0 failures/errors/skipped，
日志 `/private/tmp/csp-m2-rule-module-green.log`。
分支提交检查6/6通过，normal commit-msg hook通过。

PIT 对已提交测试候选 `5c96347` 完整复验：
**21/21 KILLED，0 SURVIVED/NO_COVERAGE/TIMED_OUT/RUN_ERROR，100%**，
processExit=0，342.33秒。
目标仍为 ApprovalRuleSelector、原六个业务测试类、PIT1.15.3、
JUnit5 plugin1.2.1、默认算子、80%阈值、单 worker、900秒预算。
ApprovalRuleSelector 与首轮候选 `6fcee93` 的 Git blob 完全相同。
原四存活点按 method、descriptor、mutator、index精确匹配，
全部 KILLED，killingTest为 ApprovalRulesTest.full-class。

证据目录 `/private/tmp/csp-m2-rule-owner-pit-recheck/`：
run.json、summary.json、original-four-recheck.json、pit.log、
report/mutations.xml 和 report/index.html。

所有测试经 Make 执行，外部目标 `/private/tmp/csp-m2-rule-tools.mk` 不入库：

```sh
make -f Makefile -f /private/tmp/csp-m2-rule-tools.mk m2-rule-mutant MUTANT=legacy-min PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f /private/tmp/csp-m2-rule-tools.mk m2-rule-test PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f /private/tmp/csp-m2-rule-tools.mk m2-rule-all PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f tests/quality/core-pit.mk core-pit PIT_STAGE=m2-rule PIT_THREADS=1 PIT_EVIDENCE=<fresh-external-directory> PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

执行环境 PATH包含/opt/homebrew/bin，TMPDIR=/private/tmp，
DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock，
Java17，Maven argLine和JUnit tempdir均为/private/tmp。
本树独立root npm ci仅用于hooks，未安装或清空主树/web共享依赖。

## 边界与后续

本报告只证明 rules 分区，不替代 writer/nodes 完整结果或云验收。
没有新增业务功能、迁移、契约、生产环境变量或 Make 接线；
测试位于原有目标类，模块 test 和既有 PIT 会自动发现。
不运行全仓重复验证；主负责整合验证。
云 v042 依赖失败，仍保持旧7291b12，本轮没有开始云E2E。
两级/取消/真实超时命令已准备，需主确认新云candidate后执行。
