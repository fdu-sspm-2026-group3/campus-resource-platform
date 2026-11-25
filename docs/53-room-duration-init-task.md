# TASK-REQ-D-005-ROOM-DURATION-INIT

2026-11-25。需求 REQ-D-005、REQ-M2-002；对应 G2-08/09 的独立初始化补充。
基线 `47e641ab595ecadbd95470ca4dd7d172b10e0bd9`，分支
`feature/REQ-D-005-room-duration-init`。用户明确授权持续完成、独立红绿和正常 hooks，
本轮按授权连续推进，不代填人工合入或运行准出。

## 目标和边界

云端真实教室的时长键可能不存在；现有 PUT 正确返回 404，生产又没有自动种子补齐。
增加 POST `/api/d/identity/v1/configs/{key}:initialize`，由受权管理员显式初始化。
键名由 `m2`、`.room.`、roomId、`.max-booking-minutes` 顺次连接；
roomId 为无前导零的正 int64，
body 仅含 value，值为 60～2147483647 的 JSON 整数。
配置初始化不创建或证明教室存在；管理员应从空间管理选择实际教室。
Identity 不拥有空间主数据，不新增跨服务 HTTP、默认降级值或自动补配置。

允许三个既有配置 Controller/Service/Repository、身份契约的新增端点、
独立测试及本组新文档。不改 seed、迁移、RBAC、其他业务服务、UI、Makefile、CI。
复用当前 SYSTEM_CONFIG_WRITE、历史表和受保护回执，不增加依赖。

## 方案与取舍

采用事务请求键锁，再以配置键 advisory lock 串行保护不存在的行；
插入使用唯一键冲突保护，已有配置一律 409 CONFLICT，不覆盖。
配置 version=1、old_value SQL NULL 的历史与首次响应回执一并提交。
同调用者、端点、幂等键和请求重放返回首次 201/body/ETag；异体 409。
每次先检查当前账号和 SYSTEM_CONFIG_WRITE，再取回执，旧 JWT 不替代当前授权。
普通 PUT 继续只更新已有配置，初始化和修改的回执作用域不同。

备选将 PUT 改成 upsert 会破坏既有缺失 404，并开放其他 namespace，故不采用。
备选重跑生产种子无法覆盖后续新教室的操作入口，且超出本轮授权，故不采用。

## 预期提交序列与验收

1 docs(docs)：本任务与边界、方案、预期序列。
2 contract(d-identity)：仅新增初始化端点和严格输入 schema；静态契约检查。
3 test(d-identity)：真实 socket HTTP/PostgreSQL 红测，无外层测试事务。
4 feat(d-identity)：三个配置类实现；原测试不改转绿，源码变更 ≤400 行。
5 docs(docs)：实际红绿、SHA、命令、主 UI/部署接线与限制。

真实测试覆盖：范围两端、namespace/body/请求键拒绝、PUT 缺失 404、
首次历史与操作者、更新后仍回放首次 201、同键异体与已有键冲突、
跨用户/路径/方法隔离、同键与不同键并发、历史/回执失败整事务回滚、
无权限、新授予权限、撤销权限、停用/删除账号。
测试仅清理 Testcontainers 的独立数据库，不触及任何运行数据库。
最终执行 identity 模块全量、契约字段 diff 和提交检查。
全栈 make verify、云运行升级和真实教室配置初始化由主线程分别验收。
