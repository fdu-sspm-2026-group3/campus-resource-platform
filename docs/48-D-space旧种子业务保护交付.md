# D-space 旧种子业务保护交付

日期：2026-11-25。空间owner原树 /private/tmp/csp-closeout-space；
代码可合 SHA：0656a17c3ca8aab86766700b39b41b7ee3afde7f。
主已合3f8fe70后，增量依次合入3a88124（红测）、0656a17（修复）。
没有改主工作树、identity、共享Make/docs06；契约既有保护行为不变，无新增API。

## 根因与新增保护

原 R__seed_space 按原名称/位置和480–1320时段寻找已有数据，管理员修改后，
重跑会重新创建旧教室或周规则。真实验收复现：周规则21→22，改名教室3→4。
V7新增space_seed_initialization，读取原seed成功历史：已有库initialized=true；
空库false。三个INSERT保护trigger只在原seed专用事务标记开启且已初始化时拒绝
原seed补写room、seat、room_weekly_open_window。标记仅由Flyway回调在精确
R__seed_space.sql执行前后设置；业务API不带标记，正常管理写入不受影响。
set_config使用事务局部标记；回滚自动清除，非事务seed执行明确拒绝。
失败事务不额外执行清理SQL，保留原迁移异常。旧V1–V6和R SQL字节不变，
不修checksum、不repair、不自动删既有异常数据。

这是原演示种子的一次初始化，不再把已存在库里的改名、软删除、清空或修改
误认成未初始化。未来新增演示资源应采用新的迁移/种子策略，不编辑原R补数据。
已被旧seed重建的数据不自动删除，需管理员盘点后显式维护。
未修改seatId/global/legacy编号；空库仍3教室、9座位、21周规则。

## 独立提交和真实验证

| 提交 | 证据 |
|---|---|
| a6b89d7 test(d-space) | 3项真实PG/Flyway全红，0 Error/Skip；改时21→22、改名3→4、V6升级重跑21→22 |
| 5be1c11 migration(d-space) | V7独立提交，已有迁移/重复2项绿，未改旧迁移 |
| 3f8fe70 fix(d-space) | 原seed回调启用；3项红测全绿，规则清空/改时/改名/global/state保留，API仍可维护 |
| 3a88124 test(d-space) | 新增真实PG失败事务回滚测试，4项3绿1 Failure/0 Error/Skip；旧会话标记回滚后仍为on |
| 0656a17 fix(d-space) | 事务局部标记及autocommit拒绝；4项全绿，回滚隔离、首次seed和正常管理写入均有效 |
| 最终全量 | 候选0656a17，144项0 Failure/Error/Skip，BUILD SUCCESS |
| 独立管理套件 | 候选0656a17，28项0 Failure/Error/Skip，包含迁移/并发/类型/日期例外/错误版本及seed保护 |
| 独立六库工具 | 候选0656a17，D-space空库V7执行8脚本、旧V4升级V7执行3；两轮原seed各1，之后再次0；两场景均绿 |
| 主最终迁移证据 | 候选e53a946，六库empty/upgrade共12场景全绿，77.36秒；两轮强制seed保护、schema一致、业务保留、再次迁移0 |

每次重跑使用旧SQL副本附加随机无语义注释，Flyway checksum变化使旧seed确实执行；
不会把未执行repeatable算通过。原SQL保持不变。
首次回调实现遇到Flyway supports的空context，已在提交前修正；真实复跑全部通过，
没有更改目标断言或将上下文启动失败当业务红测。

最新红绿日志：/private/tmp/csp-space-seed-local-red.log、csp-space-seed-local-green.log、
csp-space-seed-final-all.log、csp-space-seed-final-management.log。
独立工具报告：/private/tmp/csp-migration-space-local-guard-evidence/report.json，
运行78.80秒，编译并实际加载最新生产回调，两轮均记录其完整类名。
该候选仅空间分支，不含新identity guard和其他主分支新迁移；总体仍因identity
撤权保护失败而非零，不能称主最新六库整体已绿。

## 主接线

```sh
export PATH=/opt/homebrew/bin:$PATH
export TMPDIR=/private/tmp
export DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
make -f Makefile -f services/d-space/space-tools.mk test-space-management
make test MVN='./mvnw -pl services/d-space -am -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'
```

真实应用Spring自动注册Callback bean。独立migration工具必须复制并编译回调，
显式启用；不能只提取V/R SQL。工具e7fb1fd已做空间Callback，8ccc0b9已做
identity BaseCallback发现，8项工具回归绿。基线/候选分别从Git提取源码并
保留sha256，两轮均使用候选回调。主已交固定候选e53a946的六库联合绿报告，
本轮只核实并补文档，不重复执行；工具独立docs54记录完整结果与版本范围。
无需router/前端改动，无新增依赖；本次无前端/Go不重复UCG。
所有提交正常Husky、单scope、每块有效变更≤400；未部署/push/新派代理。

## 云端全局登记证据

主线程已通过真实v2 PUT seats/{seatId}明确登记9个原seed座位为
R{roomId}-{legacySeatNo}，确认9个seatIds、legacy、原状态稳定且同意图回放通过。
原3教室库存：room1四座A01–A04，room2三座A01–A03，room3两座A01–A02。
记录来自主线程实际运行反馈，本代理未冒称自己执行云写入。
登记前全部global空，当前云实际9座均已登记global，消费者显示新global；
历史预约/工单快照仍保留。云库存来自主实际反馈，与工具合成库库存分开记录。
不自动改种子、重编号或回写历史；平台v1仍可制造跨房间旧号重复，不能外推
全部未来数据全局唯一已完成。原“8个待登记”只适用V4种子升级夹具，不适用
当前云库存，已以真实9条纠正。

## 主最终迁移证据归档

candidate：e53a94639b6068fa5abd1463be2371858df3136a；
baseline：d9d7abde9b203fb7db4877751606be963619f363。
主已执行的报告为 /private/tmp/csp-migration-closeout-guarded/report.json；
日志为 /private/tmp/csp-closeout-migration-guarded.log。
本轮直接读取现有证据，没有重跑迁移或业务套件。

报告整体passed=true、耗时77.36秒，empty/upgrade各6服务全部passed；
无environmentFailures/cleanupFailures。两轮强制repeatable实际执行：
identity各8、space各1、notify各4，M1/M2/M3各0（无repeatable）。
六库schemaDigest空库与升级一致，业务行保留；两轮seed未恢复撤权或旧规则，
最新再次及seed后的再次迁移均为0，内容/序列/history保持。
SPACE为V7：空库执行8、旧V4升级执行3，实际加载SpaceSeedReplayGuard。

此报告中的SPACE回调源码SHA256为
cc9275a978a79b59af66f6178a0413e844555cb80761dc508ffead1966786824；
Git候选与报告副本均使用set_config(...,false)，仍是3f8fe70会话级标记。
因此六库成功结论准确关联e53a946，不外推为0656a17事务局部修复的联合结果。
0656a17的144全量/28管理及SPACE空库升级两场景绿仍由前述独立证据支持。
旧16bfaa8报告83.56秒保留为历史，本次77.36秒为主交付的最终迁移证据。
本证据覆盖迁移及合成业务夹具，不增加新候选应用启动或云全链验证声明。

repeatable尝试INSERT可消耗序列产生ID空隙，不修改已有ID/编号；
再次零执行的序列保持由工具独立断言。旧v1跨房间编号重复及历史快照边界不变。
