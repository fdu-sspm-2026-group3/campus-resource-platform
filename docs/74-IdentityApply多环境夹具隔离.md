# IdentityApply 多环境夹具隔离任务与交付

## 任务卡 TASK-D-004-IDENTITY-APPLY-FIXTURE

- 需求：REQ-D-004/005、REQ-P-013/032；对应 docs/10 的 R-12 门禁支撑增量。
- 基线：`e0598445834fb98ff477aed08ddbc7500520a9e0`。
- 分支：`feature/REQ-D-004-identity-apply-fixture`。
- 工作树：`/private/tmp/csp-identity-apply-fixture`；主冻结树不修改。
- 允许范围：`tests/infra/test_identity_apply.py` 和本独立文档。
- 目标：父 Make 选择 test 环境时，夹具的显式 dev 子调用仍使用自身配置。
- 不改生产脚本、安全校验、Make 目标、Compose 文件、实际 dev/test 配置或业务。
- 无接口契约、数据库、迁移、新依赖或部署变更。
- 用户已授权连续分块实施；保持真实红绿、正常 Husky、单 scope、每提交不超过400行。

## 根因与方案

父 `make check ENV=test` 导出已展开的 `COMPOSE_FILES`。夹具复制父环境后，
子 `make identity-apply-token ENV=dev` 继承 test 文件；原安全校验正确拒绝
不匹配配置并返回 `INVALID_COMPOSE_CONFIG`。这属于测试隔离缺陷，不是业务失败。
显式命令行注入 Compose 文件还会经 `MAKEFLAGS` 传播，须覆盖这一更强复现。

选择方案 A：仅在夹具 `setUp` 清理父 Make 控制变量和默认环境/Compose 导出，
继续让原 Make 根据子命令 `ENV=dev` 选择默认文件。每个用例主动提供的环境
overlay 和命令行 overlay 保持原有路径，显式传错配置仍必须被拒绝。
备选 B：在 `run_apply` 总是添加环境对应 Compose 文件，但还需清理 Make 控制
变量，否则已有环境前缀 overlay 用例会被父命令行覆盖；A 更小且保留原默认选择。

## 预期提交序列与验收

1 `docs(docs)`：本任务卡与方案。
2 `test(repo)`：真实父 `make test-identity-tools ENV=test` 且命令行注入 test
   `COMPOSE_FILES` 的回归；另验证 dev 子调用显式 test 文件仍被拒绝。先留红日志。
3 `fix(repo)`：仅夹具环境隔离，使原32项工具测试和新父 Make/拒绝回归转绿。
4 `docs(docs)`：填写实际红绿、退出码、提交与限制。

父入口回归使用真实 Make/Python/subprocess。嵌套子套件通过专用测试标记避免递归，
标记分支实际断言父 test 环境和 Compose 导出，不跳过用例。Docker 可执行文件
由既有夹具替代；其他凭据测试保留实际回环 HTTP，均不调用真实业务或云服务。
原生产审批、秘密文件、token一致性、仅选定消费者和显式 overlay 断言保持。

验收通过现有 `make test-identity-tools`，分别使用默认 dev 与父 test/Compose
注入；随后运行已有契约、跨库、伪测试、追踪和提交门禁。不重复 Java/业务 scope
测试，不以本工具套件结果代替主线程 whole verify。
证据写入仓库外新目录
`/private/tmp/csp-identity-apply-fixture-evidence-20261126`，红绿日志分开保留。
