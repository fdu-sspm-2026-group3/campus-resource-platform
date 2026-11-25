# D-space 日期例外与错误域修复交付

日期：2026-11-25。工作树 /private/tmp/csp-closeout-space，原空间分支。
已合类型基线561cb5a，本轮不改type、旧迁移、前端、其他服务或共享docs/06。
用户持续授权覆盖P0修复；六库迁移验收后置，未实现自动种子批量改号。

## 非空日期例外

读取 Herschel 34eee7d 的 docs55、真实provider日志和双服务测试：
`room_open_exception_window` INSERT有5列、5参数但6占位符，PG驱动报
`No value specified for parameter 6`，保存2026-12-01 00:00–00:30返回500。
原契约明确支持非空日期例外覆盖周规则，不需要改契约或schema。

| 提交/验证 | 实际结果 |
|---|---|
| 7b7d438 test(d-space) | 真实HTTP/PG新增2项全红，创建201/更新200实际500，0 Error/Skip |
| 87e3be8 fix(d-space) | 仅改为5占位符，独立Make套件加入新回归 |
| 修复定向回归 | 日期例外2+类型3共5项全绿，重放、审计、LAB保留、v1更新均验证 |
| 修复后全量D-space | 137项，0 Failure/Error/Skip |
| 重建provider、复跑Herschel原6项 | 6/6全绿，非空例外经M1覆盖周规则；独立provider与M1 PG |

未手写响应、未访问或手改provider数据库、未修改M1测试。
实际运行的是34eee7d工作树原SpaceConsumerHttpIT，通过Make显式选名执行；
没有把未激活Failsafe的make it当作执行证据。
当次重建jar SHA256：
`76e9f4034775a75cc6bb544796c2bc7ea4222e7a8be106319fb27e70a2a963f8`。

## v1错误枚举治理

主报告127 breaking中的D-space43条均来自共享Error.code枚举扩展。
核对实际比较基线bca3dd9及d9d7abd：旧v1已有9个码，包括
SEAT_NO_DUPLICATED、ROOM_HAS_ACTIVE_SEATS和幂等异体码；本轮仅新增
UPSTREAM_UNAVAILABLE。保留原有码含义，不把已有专门冲突降级为通用CONFLICT。

恢复原ErrorCode9项，新增CurrentError/CurrentErrorCode仅v2使用。
所有v2错误响应改用独立响应schema，并复制原追踪/版本响应头。
既有v1响应仍使用Error；原错误码、HTTP状态、权限检查顺序不变。
唯一映射：v1权限上游无法确认时，仍503并拒写，code=INTERNAL_ERROR，
details.reasonCode=UPSTREAM_UNAVAILABLE；v2直接返回UPSTREAM_UNAVAILABLE。
未降低权限要求，没有把503当成功或绕过撤权后幂等前置校验。

| 提交/验证 | 实际结果 |
|---|---|
| d09aa55 contract | 旧v1 enum恢复，v2 CurrentError独立 |
| 1425574 test | 真实HTTP/PG3项2绿1红，v1错误期望INTERNAL_ERROR实际UPSTREAM_UNAVAILABLE |
| 17f3f7d contract | 补顶层v1/v2 503表达说明 |
| 666a844 fix | ApiError只映射v1新增码；3项转绿，管理套件24/24 |
| 0346df7 contract | 独立错误响应保留追踪/版本头 |
| 字段兼容检查 | 比较bca3dd9旧契约与本树：0 breaking / 0 unsupported |
| 最终D-space全量 | 140项，0 Failure/Error/Skip，BUILD SUCCESS |
| 最终版本重建jar再次双服务验证 | 6/6全绿，0 Failure/Error/Skip |

字段检查使用主已开发工具的真实Difference，经过仓库外临时Make入口执行；
没有修改schema检查器，也没有忽略或过滤D-space告警。
不代表其他模块的字段差异已解决，不再次运行既有dev烟测或完整云联调。
本轮仅Java/契约改动，无前端/Go变更，不重复前轮UCG；此前Quick无有效结论。
AGENTS无新增自动变动；提交正常Husky，单scope、每块有效变更小于400行。

## 主接线和环境

日期修复可先合7b7d438、87e3be8；错误治理代码可增量到666a844，
0346df7仅补契约追踪头。本轮新增独立docs48，未修改先前已合文档。
主云7291b12正在构建的镜像不包含本修复，需下一候选重新构建。
provider jar已重建；后续必须使用最新jar或主构建产物，不复用旧含缺陷jar。
最终0346df7源码重建jar SHA256：
`677d0cfb8d92175cc4bb3754f53288af02e5f1f3b399afe969125b5d7bc6915c`，
再次用于Herschel原6项双服务测试全部通过。

```sh
export PATH=/opt/homebrew/bin:$PATH
export TMPDIR=/private/tmp
export DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
make -f Makefile -f services/d-space/space-tools.mk test-space-management
make test MVN='./mvnw -pl services/d-space -am -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'
make build-java MVN='./mvnw -pl services/d-space -am -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'
# 在已合Herschel测试的主树，使用上一步jar的绝对路径：
export CSP_SPACE_TEST_JAR=/private/tmp/csp-closeout-space/services/d-space/target/d-space-0.1.0-SNAPSHOT.jar
make test MVN='./mvnw -pl services/m1-seat -Dtest=SpaceConsumerHttpIT -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'
```

日志留仓库外csp-space-exception-{red,green,all,build,consumer}.log、
csp-space-error-{red,green,all,build,contract-final,contract-final-check}.log。
最终双服务日志为csp-space-error-final-consumer.log。

## 全局号管理登记边界

现有v2 PUT seats/{id}已经支持reserveNumber登记全局表并更新global_seat_no，
不改legacySeatNo或seatId；登记成功后consumer seatNo显示新global，状态true。
按明确盘点的旧座位登记R{roomId}-{legacySeatNo}是可审查的管理操作，
不是自动seed迁移。须确认不超过64字、无首尾空格、未被现有或历史保留号占用。
每座位同意图固定键/请求体；响应丢失原体重放，换键重复同号可能返回409。
8个待登记只适用V4种子升级库，空库V5先于种子执行可能9个待登记，以实际盘点为准。
历史预约/工单快照不自动回写，新实时查询显示新号；关联仍使用稳定ID。
v1跨房间旧号重复仍允许，全局唯一仅覆盖已登记v2编号，不称整体完成。

剩余：主下一候选镜像/云验证、M2完整多级链、六库迁移验收。
无部署、无push、无新代理、无共享依赖安装或清理。
