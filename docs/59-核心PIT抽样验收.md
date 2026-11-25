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
每阶段1个PIT worker，阶段预算15分钟，顺序执行，先m3验证基础能力。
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
