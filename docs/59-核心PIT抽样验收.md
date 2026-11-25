# 核心PIT抽样验收

TASK-REQ-P-026-CORE-MUTATION，需求 REQ-P-026、REQ-P-027。
用户授权持续分阶段实跑；固定基线e53a946，独立工作树
feature/REQ-P-026-core-mutation。只新增tests/quality工具与本docs59，
不修改父POM、共享Make、契约、服务源码或现有业务测试，不部署或push。

目标：使用父POM已有PIT1.15.3、JUnit5插件1.2.1、mutationThreshold=80，
真实生成XML/HTML并记录杀死、存活、无覆盖、超时与错误。每组独立验收，
不能用高分组稀释低分组。范围为核心抽样，不声称全服务或全仓达标。
备选全服务PIT会大量覆盖DTO和慢HTTP测试，超出本次核心抽样与资源预算。

固定被变异类与现有测试：

|组|targetClasses|targetTests（包名前缀com.fudan.csp省略）|
|---|---|---|
|m3|m3ticket.domain.ticket.TicketStateMachine|m3ticket.domain.ticket.TicketStateMachineTest|
|identity|didentity.application.RbacAuthorizationService、AuditAccess|didentity.application.RbacAuthorizationTest、IdentityAuthorizeHttpTest、CrossSubjectAuthorizeHttpTest、IdentityAuditHttpTest、ConfigCurrentAuthorizationHttpTest|
|m1|m1seat.domain.BookingTimePolicy、m1seat.application.RoomClaimService|m1seat.ReservationCreationHttpTest、RoomClaimHttpTest|
|m2|m2room.application.ApprovalRuleSelector、BookingApprovalWriter、WorkflowNodes|m2room.api.ApprovalRulesTest、SerialWorkflowTest、WorkflowSchedulingTest、RoomBookingPermissionTest、ClaimConfirmationTest、VersionCompatibilityTest|
|notify|dnotify.application.InboxService、RetryPolicy、ScheduledDispatcher|dnotify.InboxTest、RetryOutboxTest、ScheduledDispatchTest、ScheduledFailureRecoveryTest|

默认变异算子，不排除方法或行，不修改业务断言，不提高容错阈值。
默认每阶段1个PIT worker，阶段预算15分钟，先m3验证基础能力。
后续完整M2类分区可显式PIT_THREADS=2；每个变异仍独立JVM和真实数据库。
资源/工具失败、原测试失败、无报告、NO_COVERAGE/TIMED_OUT/RUN_ERROR
均明确记录；不把超时当“测试杀死”，不能报告伪造100%。
仅真实KILLED计入严格杀死率，未KILLED/总数也必须≤20%才能宣称本抽样达标。
存活具体行/算子/描述交owner树独立行为红测→必要fix，验收树不修改业务。

预期提交链：

1 docs(docs)：任务范围、预算、执行顺序。
2 test(repo)：报告解析与证据门禁先红，含无覆盖/超时/空报告。
3 feat(repo)：独立Make目标、固定抽样与报告工具。
4 docs(docs)：实际各阶段结果、日志与HTML/XML、owner缺口交接。

原始报告保存仓库外私有目录，记录baseline/candidate/tool SHA与实际命令。
执行统一经Make；新工具仅用标准库，不新增生产依赖。

## 已完成阶段与可合工具

工具可合候选a8ffac6，业务固定基线e53a946；tests/quality与本docs新增。
真实报告（不是测试断言常量或人工推测）：

|阶段|变异数|KILLED|SURVIVED|NO_COVERAGE/超时/错误|存活率|结论|
|---|---:|---:|---:|---|---:|---|
|M3状态机|11|10|1|0/0/0|9.09%|此抽样达标，保留1存活|
|公共授权|13|13|0|0/0/0|0%|此两类抽样达标|
|M1校验与claim|29|26|3|0/0/0|10.34%|此两类抽样达标，3个缺口待owner补测|

M3首轮用原PIT/JUnit5方法粒度，62秒含首次已声明依赖下载；
报告/private/tmp/csp-core-pit-m3-first/report/index.html与mutations.xml。
公共授权82秒，AuditAccess 8/8、RbacAuthorizationService 5/5杀死；
报告/private/tmp/csp-core-pit-identity-isolated-v6/report/index.html与mutations.xml。
各目录summary.json、run.json、pit.log保存实际命令、候选与原始输出。
公共授权实际运行候选a8ffac6；没有扩大SQL RBAC仓储或所有授权边界覆盖声明。

M3唯一存活：TicketStateMachine第36行lambda$static$0返回集合被替换为空集。
原XML记录SURVIVED，尚未判定为等价或真实测试缺口，不扣除分母，不报100%。
需要owner进一步核验初始化变异在PIT的static加载行为与原状态流测试。

M1实际运行候选a8ffac6，167.27秒，报告
/private/tmp/csp-core-pit-m1-first/report/index.html与mutations.xml。
BookingTimePolicy与RoomClaimService均实际进入变异；没有无覆盖或超时。
三个SURVIVED全部来自RoomClaimService.claim的VOID_METHOD_CALLS：

|行|移除调用|已知证据|owner独立树的行为测试建议|
|---|---|---|---|
|44|RoomBlockService.validateKey|现RoomClaimHttpTest helper总构造合法键，缺少错误键请求|真实HTTP错误来源/业务单号键及超长键应拒绝；阻断、冲突回执、状态日志均零副作用|
|45|RoomBlockRepository.lockSource|同来源事务锁7103；现并发测试仅同时启动，不固定交错|真实PG外部事务持同source/ref advisory锁，观察claim等待，释放后返回；再核验同source重放及唯一副作用|
|66|ReservationCreationRepository.lockRoom|教室事务锁7102；同样缺少确定交错|真实PG外部事务持同room advisory锁，观察claim等待；释放前提交竞争预约，claim应读到并拒绝冲突|

锁调用存活证明当前抽样测试不能杀死移除锁的变异，尚不证明原实现有缺陷。
补测不以mock调用次数替代事务行为，不改此验收树的业务测试。
M1上述三条与M3初始化存活均保留原分母，达80%仍需交接缺口。

用户后续授权独立M1行为补测，feature/REQ-P-026-m1-claim-behavior，
只新增RoomClaimBoundaryHttpTest，不改Carson的completion写集。
三处调用移除各产生真实HTTP/PG行为failure，原实现新增3项及原6项共9绿。
test 3b8f518，docs HEAD fa1bd76，详见独立docs60-M1-claim变异缺口行为补测.md。
相同两类默认算子再实跑：29/29 KILLED，零存活/无覆盖/超时/错误；
XML原44/45/66行均由RoomClaimBoundaryHttpTest.full-class杀死。
报告/private/tmp/csp-m1-claim-pit-recheck-v2/report/index.html与mutations.xml，
基线e172985、测试3b8f518、工具e704ca0分别记录，不冒称整个M1全覆盖。

## M2首次预算退出与完整分区

/private/tmp/csp-core-pit-m2-first实际候选41c81cf，原3类6测试完整范围。
PIT覆盖扫描后创建130变异；900.39秒退出124，XML未闭合，
summary为FAILED/PIT_XML_REQUIRED；不能给完整分数或声明80%通过。
保留原日志与部分HTML，其中已产生BookingApprovalWriter的52 KILLED、
16 SURVIVED、3 NO_COVERAGE，以及WorkflowNodes的1 KILLED。
这是部分结果，不把它作为完成报告，不删存活或从分母扣无覆盖。
已见缺口涉及v1待同步取消边界、接管记录语义、过载入口未覆盖；
必须等完整类报告再逐条交owner补行为测试。

按原类拆为m2-rule/m2-writer/m2-nodes，各阶段保留原全部6测试，
不排除任何方法、行或算子，分别保留mutationThreshold80和900秒预算；
三个阶段全部完成才算原M2范围完成，规则高分不能掩盖writer低分。
PIT_THREADS仅1或2，实际值记录run.json；2worker只并行独立变异JVM，
不改变超时/错误不算kill的严格门禁。

完整m2-rule报告已完成：21变异、17 KILLED、4 SURVIVED，
存活率19.05%，0无覆盖/超时/错误，父80%门禁与严格门禁通过。
候选6fcee93，325.1秒；/private/tmp/csp-core-pit-m2-rule-first/
保存summary.json、run.json、pit.log及report/index.html、mutations.xml。
ApprovalRuleSelector剩余4处：第21行legacy timeout下限1和上限525600
各一个CONDITIONALS_BOUNDARY；第44行节点数8上限边界；第45行层级连续性。
owner补测应真实核验合法配置两端仍接受、8级链可选取，以及历史节点层级
断档拒绝且不创建申请；不以达80%为由隐藏剩余边界覆盖不足。
writer/nodes完整阶段仍需报告，不能用rule通过代替原M2范围完成。

完整m2-nodes报告已完成：38变异、30 KILLED、8 SURVIVED，
严格杀死率78.95%，父80阈值真实失败，0无覆盖/超时/错误。
/private/tmp/csp-core-pit-m2-nodes-first保存report/index.html、mutations.xml，
summary.json/run.json/pit.log；候选e151487，PIT进程590.81秒。
实际overlay固定1worker覆盖了命令行2，thread记录仅一个工作线程，
不把run.json命令参数误称实际2。工具8a2d077修正overlay接线，
当前writer/nodes原运行保留，不因工具配置重启或隐藏首次结果。

WorkflowNodes八条存活交owner补测：第103行expire事务调用被移除；
第107行expireDue返回0；第98行expireLocked省略finish；第101行返回false；
第112行扫描计数递增改递减与条件取反；第113行扫描返回0；
第93行WorkflowEvents.record被移除。
有意义行为应核验真实到期节点EXPIRED、未开始节点CANCELLED，
同事务更新申请及事件outbox、扫描准确计数且不重复产生事件；
不能只看申请状态或忽略扫描返回值就认为超时全链已覆盖。

给Pauli优先的一项真实边界：构造一个到期的两级链，expireDue返回1，
当前节点EXPIRED、未开始节点CANCELLED，申请结束与事件outbox同事务，
再次扫描返回0且不重复事件。该项针对98/107/112/113行，其他存活仍保留。
用户要求有限收尾，writer真正双worker当前轮结束后不再重复同范围；
需要owner新增有意义行为测试后才触发下一次业务候选验证。

writer单类首轮900.44秒退出124，summary为PIT_XML_REQUIRED，
/private/tmp/csp-core-pit-m2-writer-first保留部分HTML与未完整XML。
扫描实际71变异，部分HTML49 KILLED、15 SURVIVED、3 NO_COVERAGE，
缺4条未完成，不能把该部分分数称完整验收。原因包含实际仅1worker，
工具修正8a2d077后以原类/原6测试和真正2worker在新目录
/private/tmp/csp-core-pit-m2-writer-two-workers重跑。没有削减难测方法或算子。

修正worker接线后的writer完整报告已出：71变异、52 KILLED、
16 SURVIVED、3 NO_COVERAGE，严格杀死率73.24%，未杀死率26.76%，
存活率22.54%；0超时/错误。父80门禁真实退出1，候选9fba51d，
546.74秒，实际2worker。上述目录report/index.html、mutations.xml与
summary.json/run.json/pit.log均完整，原预算退出目录仍保留。
本原业务候选不再重复跑；需有意义补测或owner修复候选后再验。

writer缺口按原XML交owner，不直接判定原业务实现有缺陷：

|方法/行|状态/算子|owner需要核验的行为|
|---|---|---|
|apply 54/59|2条NO_COVERAGE/NULL_RETURNS|兼容过载入口实际使用与返回投影；不从分母剔除|
|apply 81|NO_COVERAGE/NULL_RETURNS|到期动作返回409及持久回执后重放|
|apply 68/69|2条SURVIVED/NEGATE_CONDITIONALS|v1待同步状态撤销仍拒绝、不得绕过v2链|
|apply 91/95|2条SURVIVED/NEGATE_CONDITIONALS|接管与转交当前节点及TAKEN_OVER/TRANSFERRED记录区分|
|apply 110|2条SURVIVED/NEGATE_CONDITIONALS|批准/拒绝/撤销批准/撤销拒绝事件正确|
|apply 65/91|2条SURVIVED/VOID_METHOD_CALLS|requireOwner/requirePending内部保护与入口已有保护是否冗余；保留存活|
|apply 85/110|2条SURVIVED/VOID_METHOD_CALLS|撤销开始及审批结果记录/事件outbox不能遗漏|
|approvalCheck 39/46/48|5条SURVIVED，4条件/调用+1返回|非当前身份拒绝、非末级/撤销/到期不能提前availability；末级正常检查应发生|
|requireOwner 139|SURVIVED/NEGATE_CONDITIONALS|cancel申请人及非cancel审批身份边界|

HTTP入口可能提前做相同防御，单个内部检查移除仍有外层保护；
未经独立行为证据不能把它们称鉴权漏洞或随意标记等价。

## Notify完整首轮未通过

/private/tmp/csp-core-pit-notify-first完整HTML/XML已出，实际候选e704ca0，
862.69秒，退出1是PIT分数68低于原80阈值（非工具/容器失败）。
59变异：40 KILLED、16 SURVIVED、3 NO_COVERAGE，严格杀死率67.80%，
SURVIVED率27.12%，未杀死率32.20%；超时/错误均0。保留实际失败。
各类：InboxService 14/18，RetryPolicy 4/8，ScheduledDispatcher 22/33。
报告report/index.html、mutations.xml与summary.json/run.json/pit.log均在上述目录。

补测方向：Inbox第36行size合法边界、第47行page×size分页、第53行64字符ID；
RetryPolicy第51/52行精确退避时刻/首次退避及shouldRetry两处无覆盖；
ScheduledDispatcher第99行真实SMTP afterCommit无覆盖，第103/106/119/124行
updatedAt/sentAt清理/渠道与尝试留痕，第121行地址选择，第125/141行
失败转成功与耗尽边界，第131/138行最后错误清理/更新。
不靠去掉难测类或无覆盖方法达标，继续通知owner独立树补有意义行为测试。

通知独立补测候选最终aa8e971（测试a273aad祖先），只新增4测试文件及docs61；
原三核心类/原四测试保留。相同59变异完整复验：56 KILLED、3 SURVIVED，
0无覆盖/超时/错误，严格94.92%通过80，实际1worker，Maven11:31退出0。
报告/private/tmp/csp-notify-pit-behavior-recheck/report/index.html及mutations.xml，
summary.json/run.json记录业务a3668f3、测试a273aad、工具e704ca0。
Inbox18/18、RetryPolicy7/8、ScheduledDispatcher31/33；原40/59失败目录保留。
剩余地址选择、耗尽日志条件、负index归零边界3条存活不扣分母，
详见docs61-通知核心变异行为补测.md，不宣称100%或全服务覆盖。

## 本轮核心结论与未完成

|抽样|KILLED/总数|存活/无覆盖|严格80结论|
|---|---|---|---|
|M3状态机|10/11|1/0|通过，static初始化存活未归为等价|
|Identity两类授权|13/13|0/0|通过|
|M1时间校验/claim补测后|29/29|0/0|通过，原三处真实红→行为补测→PIT杀死|
|M2规则选择|17/21|4/0|通过，4边界已交Pauli|
|M2 WorkflowNodes|30/38|8/0|未通过78.95%，到期收尾/事件/计数补测已交|
|M2 BookingApprovalWriter|52/71|16/3|未通过73.24%，完整报告保留|
|Notify三核心补测后|56/59|3/0|通过94.92%，首轮失败保留|

全部既定抽样类都已产生完整报告；没有未跑类。M2两个分区未达80，
因此不能宣称本轮所有核心达标。需owner有意义行为候选后验证，
不继续重复原候选、不弱化阈值或排除难测方法。没有业务源码修复、部署或push。

## PIT生命周期问题与工具适配

原identity运行/private/tmp/csp-core-pit-identity-first反复TIMED_OUT，
thread证据显示IdentityAuditHttpTest的BeforeEach等待Hikari借连接，
对应JUnit5插件1.2.1每方法重新启动/停止Testcontainers而Spring缓存旧context。
停止无效运行后记录退出143、PIT_XML_REQUIRED，不报告杀死率。
原M1的AfterAll关闭static HTTP夹具同样不适合方法逐次启动。

工具在仓库外生成POM overlay与小型PIT execution plugin，
仍用现有JUnit5 1.2.1检查环境、真实JUnit5执行原测试类全部方法/参数用例，
每变异独立JVM（mutationUnitSize=1）以保留static容器/HTTP生命周期。
Spring TestExecutionListener每类前后关闭旧context，不替换业务依赖。
适配探针真实验证close/reload/close、原两测试全部执行、AfterAll一次，
以及故意失败断言真实传给PIT；日志/private/tmp/csp-core-pit-lifecycle-green.log。
实际minion thread确认执行PitClassTestUnit，避免只发现plugin就宣称生效。

工具加载前几次失败保留identity-isolated、v2/v3/v4/v5目录：合法相对父POM、
PIT要求manifest title/vendor、priority升序、显式SUT工具jar接线问题；
这些均无可信报告，不混为业务变异结果。v6实际完整13变异通过才算有效。
原父POM、服务源/测试全部不变；外部overlay保留mutationThreshold80、
默认算子、1worker；每变异60秒附加执行预算只容纳真实容器启动，
超时仍严格记失败、不算KILLED。900秒从test-compile及PIT进程启动计时；
此前依赖类路径准备、工具jar编译与本地安装另计，不宣称总墙钟上限。

## 复现Make命令

```sh
export PATH=/opt/homebrew/bin:$PATH
export TMPDIR=/private/tmp
export DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
make -f Makefile -f tests/quality/core-pit.mk \
  test-core-pit-tools test-core-pit-context test-core-pit-classunit \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python
make -f Makefile -f tests/quality/core-pit.mk core-pit \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python PIT_STAGE=identity \
  PIT_EVIDENCE=/private/tmp/csp-core-pit-identity-new-run
```

PIT_STAGE固定选m3/identity/m1/m2/notify，或完整分区m2-rule/m2-writer/m2-nodes；
每组一个新证据目录，拒绝覆盖旧报告。PIT_THREADS默认1，可显式2。
合入独立行为补测后，m1-followup与notify-followup保留原类/原测试，
只追加已交付的行为测试类，避免复现时遗漏补测又跑旧报告。
主可直接第二个-f，无需修改共享Make。PIT core使用真实数据库但不部署，
不执行SMTP外部发信；测试SMTP夹具若被原通知测试使用仅本地测试收件。
尚需M2/通知实际报告及存活交接，不把当前工具绿宣称整轮核心全达标。
