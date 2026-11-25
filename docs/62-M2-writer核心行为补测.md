# M2 writer核心行为补测

TASK-REQ-P-026-M2-WRITER，基线a109996，独立分支
feature/REQ-P-026-m2-writer-behavior。用户授权继续收尾，不逐块暂停。
范围仅新增ApprovalWriterBoundaryTest及本文，现契约不变。
不修改Pauli的WorkflowNodes/ApprovalRuleSelector或其测试，不改业务源码、
共享Make/POM、已合迁移；不部署、push、安装共享依赖或跑全仓。

原writer完整报告71变异52 KILLED、16 SURVIVED、3 NO_COVERAGE，
严格73.24%未达80。新增真实HTTP/PG行为测试优先覆盖3无覆盖：
两个兼容apply过载入口、writer内到期回执分支；核验本人/当前节点保护、
末级approveCheck实际M1请求、v1取消边界和历史结果重放。
HTTP创建申请后直接调用真实事务writer验证被上层保护遮住的内部边界，
不mock数据库、writer或节点规则。真实M1 HTTP夹具只提供外部依赖响应。

提交序列：
1 docs(docs)：任务范围、证据和预算。
2 test(m2-room)：按既有契约新增行为测试，先独立移除调用/条件变异红，
  再原实现绿；每块≤400行、正常Husky、单scope。
3 docs(docs)：红绿证据与候选。
4 一次同71默认变异PIT：保留原6测试并追加新类，900秒实际2worker。
5 docs(docs)：完整结果/存活/无覆盖/工具失败，不伪称100%。

备选只扩普通HTTP测试无法验证上层保护遮住的writer内部检查；
本方案保留HTTP对外行为，并对真实事务writer的返回和数据库副作用做断言。
不为了达到80删除原测试、排除方法或缩减难测类。

2026-11-26 第一块已交069dc54，新增153行、7个真实HTTP建单/事务writer/PG测试。
先执行仓库外精准删除，再原实现7/7绿。原3个NO_COVERAGE的line54/59/81
分别得到null断言失败；归属调用移除分别导致非申请人撤销和历史回执越权，
当前节点调用移除导致后级审批人可越级驳回。有效红均0Error/0Skip。
证据：/private/tmp/csp-writer-boundary-red2-{apply-owner,check-owner,short-return,
target-return,due-return}/run.json及test.log；当前节点的合法理由复验在
/private/tmp/csp-writer-boundary-red3-current-node，确认为未抛403。

准备错误不计红：初次摘要不是64位hex，触发PG约束（red-apply-owner）；
第二版当前节点理由短于五字触发PG约束，仅red3最终结果计有效红。
首次原绿7项中1Failure是LongNode首次响应与jsonb IntNode重放比较差异；
保留green1log，统一JSON序列化表达后green2log为7/7，内容断言不删。
提交069dc54正文误写175行，实际git diff为153行，本处更正。

第二块379b3f0，新增五项HTTP行为（合计12项）：末级M1精确时段与服务凭证，
冲突409不落回执、同键后成功、重放不复查或重发；中间/取消审批不做M1复查；
取消请求/批准/拒绝记录及通知审计outbox、释放仅一次；v1允许未审批直接取消，
拒绝同步中取消和取消链历史回执；实时权限撤销仍在回执重放前403。
四个精准删除探针均1Failure/0Error/0Skip，位置：
/private/tmp/csp-writer-boundary-red4-{cancel-record,action-record,cancel-check,legacy-boundary}。
真实缺记录/200变409/409变200失败信息及哈希在各run.json，源码从未修改。

定向原6类加新增类，实际40Tests/0Failure/0Error/0Skip、46.253秒：
/private/tmp/csp-writer-boundary-module-green.log。379b3f0提交正文误写42项，
以Surefire实际40项为准。随后仅方法名补REQ编号，新增12/12复验绿：
/private/tmp/csp-writer-boundary-final-test-green.log。
正常Husky，单scope；测试首次红时名与最后REQ前缀名的对应是一一相同方法。
旧测试和生产源码均未改，不将外部HTTP夹具称为真实M1/identity/notify整栈联调。

待执行最终PIT：只BookingApprovalWriter同71默认变异，原六类加本新类，
mutationThreshold=80、budget=900s、threads=2；外部Make薄入口只追加新测试类，
使用仓库已合prepare_pit.py/run_pit.py和完整JUnit类生命周期插件。
