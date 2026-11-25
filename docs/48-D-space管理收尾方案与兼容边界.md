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
- V5 先盘点全表（包括注销记录）seat_no 重号，发现重复即拒绝迁移，不自动改号。
- 无重复时把已有 seat_no 登记到全局编号保留表，编号修改后仍保留旧号，不复用。
- v1 后续写入只维护旧编号；v2 新增/修改维护全局编号，数据库唯一及编号保留表防并发重号。
- v2 教室院系允许 null，visibility 必须为 CAMPUS；v1 不列出这些新增校级资源，
  对它们返回 404，避免给既有整数 DTO 返回 null。没有改造既有教室的院系值。
- 已有整数院系、CAMPUS 可见范围继续支持；v2 更新不能把既有 v1 可见教室改为 null。
  新校级教室可在 v2 维护。这样不让原有 v1 资源突然消失。

备选是直接修改 v1 全局约束和 nullable 响应，交付较短，但破坏已有调用。
完整复制一套 v2 主数据表会产生两套资源 ID 和跨模块映射，维护代价更高。
选择共享稳定 ID、独立编号投影与显式版本入口。

v2 是管理入口，不替代 M1/M2/M3 的现有消费契约。校级新资源供学生预约的 v2
消费切换由主代理另行安排，不能把“管理端可维护”写成“所有消费方已支持”。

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
写入前向 D-identity authorize 验证当前 SPACE_MANAGE，不能仅依赖旧 JWT 权限。
页面使用当前会话、可用契约、未知结果重试同键；提供修改、启停、注销、批量登记
及开放规则完整维护，权限失去时立即移除写入口；375px 基本可用。

只修改用户授予的契约、D-space、admin/seat、space-admin.ts、独立 docs/48-*。
环境操作与验证用现有 Make 目标；需要补充的目标由独立服务 mk 承载。
最终前端 UCG Quick 只执行一次，不把空 unconfirmed 结果计为通过。
