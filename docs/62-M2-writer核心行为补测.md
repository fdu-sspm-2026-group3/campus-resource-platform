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
