# D-space 管理收尾方案与兼容边界

日期：2026-11-25；任务：REQ-D-007/008/009/010/011、G1-31。
基线：d9d7abde9b203fb7db4877751606be963619f363。
分支：feature/REQ-D-008-space-management；仅本地提交，不部署、不推送。

用户明确授权持续收尾及正常 Husky 提交，覆盖逐块暂停；保留契约、真实红测试、
独立迁移、实现、文档的实际顺序，单 scope、每块不超过 400 有效行。
这项授权不代表非作者评审、正式契约冻结或人工准出已经完成。
已完整读取 AGENTS、docs/09/10/11、D-space 设计及评审、兼容方案和 v1 契约。

## 兼容选择

既有 v1 为房间内 seatNo 唯一、departmentId 为整数。直接增加全表 seat_no 唯一索引
会拒绝 v1 原本合法的跨房间同号，不能同时声称全局唯一和 v1 写入兼容。
选择新增 v2 管理投影，沿用稳定 roomId/seatId，但单独维护 global_seat_no：

- v1 的 seatNo 仍映射 seat_no；v2 seatNo 映射 global_seat_no。
- v2 返回 legacySeatNo，未登记全局编号时 seatNo=null；此时不声称编号登记完成。
- V5 盘点全表（包括注销记录）seat_no 重号，重复号拒绝自动登记，保留原编号。
- 不重复的旧号同号登记到全局编号保留表；重复号的座位待人工明确分配，不自动改号。
- v1 后续写入只维护旧编号；v2 新增/修改维护全局编号，数据库唯一及编号保留表防并发重号。
- v2 教室院系允许 null，visibility 必须为 CAMPUS；v1 不列出这些新增校级资源，
  对它们返回 404，避免给既有整数 DTO 返回 null。没有改造既有教室的院系值。
- 已有整数院系、CAMPUS 可见范围继续支持；v2 更新不能把既有 v1 可见教室改为 null。
  新校级教室可在 v2 维护。这样不让原有 v1 资源突然消失。

备选是直接修改 v1 全局约束和 nullable 响应，交付较短，但破坏已有调用。
完整复制一套 v2 主数据表会产生两套资源 ID 和跨模块映射，维护代价更高。
选择共享稳定 ID、独立编号投影与显式版本入口。

v2 管理入口不替代 M1/M2/M3 的消费契约。新增 `/api/d/space/v2/consumer`
完整只读查询已实现；实际客户端切换由主代理安排，不能称“所有消费方已支持”。

## 预先分块

1 docs(docs)：本方案与兼容决定。
2 contract(contracts)：补齐四管理操作语义、规则维护读取、v2 投影、SPACE_MANAGE。
3 test(d-space)：独立 HTTP/签名 JWT/PG 夹具及四操作真实红测试。
4 migration(d-space)：V5 全局编号映射/保留与校级资源标记，保留 V1–V4。
5 feat(d-space)：按教室/座位事务与持久回执分块实现四操作、审计 outbox。
6 test(d-space) → feat(d-space)：v2、规则读取/替换、权限撤销及并发边界。
7 test(web-admin)：现有 Vue renderer 驱动真实页面行为，文件限定 admin/seat。
8 feat(web-shared)：space-admin API 客户端；feat(web-admin)：真实 CRUD 页面。
9 chore(d-space)：独立 Make 扩展入口，交由主代理接入，不修改 Makefile。
10 docs(docs)：实际红绿、迁移、验证、SHA、权限/路由接线和未知项。

各实现块预先限制为独立模块，完成即提交，禁止事后拆分。中间依赖尚未齐全时
如实记录仍红的测试；不弱化断言，不把启动或夹具错误算作业务红灯。

## 验收重点

真实 PostgreSQL 和请求独立事务验证：原四操作成功/错误/回放；同键异体 409；
同键并发单副作用；跨键并发登记/注销与座位启停共享 room 锁；全局号并发冲突；
例外覆盖、关闭、24:00、规则省略保留和空数组清空；审计与回执和主数据原子提交。
写入前向 D-identity authorize 验证当前 SPACE_ADMIN，不能仅依赖旧 JWT 权限。
页面使用当前会话、可用契约、未知结果重试同键；提供修改、启停、注销、批量登记
及开放规则完整维护，权限失去时立即移除写入口；375px 基本可用。

只修改用户授予的契约、D-space、admin/seat、space-admin.ts、独立 docs/48-*。
环境操作与验证用现有 Make 目标；需要补充的目标由独立服务 mk 承载。
最终前端 UCG Quick 只执行一次，不把空 unconfirmed 结果计为通过。

## 最终更正与已核实事实

用户最初提示 SPACE_MANAGE，2026-11-25 明确纠正；实际 identity 种子目录是
SPACE_ADMIN（R__seed_identity.sql 和 R__seed_z_identity_catalog.sql）。
57491f8 契约、8beaf4a 测试、13b78a6 实现已恢复正确名称；不修改 identity。
本方案中的已交付当前权限统一为 SPACE_ADMIN。

原种子9个座位：A01三条、A02三条、A03两条、A04一条。
真实V4含种子库升级V5后，盘点3组重号；8个座位待全局登记，A04同号登记。
初版95ff7a2采用整迁移拒绝，后经盘点在本轮未合并/未部署V5上改为拒绝自动登记；
V1–V4及repeatable种子均未修改。371b8f2修正重复执行丢失回执约束，PG验证通过。
空库上V脚本先执行、repeatable种子后执行，因此新空库种子全局号仍待登记；
不把顺序差异掩盖成所有种子已登记，也不自动重编号。

**全局唯一只适用于已登记的v2全局编号。** v1后续仍可产生房间间重复旧号，
未登记座位的消费seatNo回退旧编号；不能把REQ-D-008整体全局唯一标为完成。
