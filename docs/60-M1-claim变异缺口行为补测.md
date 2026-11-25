# M1 claim变异缺口行为补测

TASK-REQ-P-026-M1-CLAIM；用户授权从核心PIT验收转为独立追加M1 claim行为测试。
工作树feature/REQ-P-026-m1-claim-behavior，基线e172985。
只新增RoomClaimBoundaryHttpTest与本记录；Carson的completion源码、契约、
迁移、测试均不修改。既有claim契约已经规定键格式与共用教室事务锁，
本次验证原行为，不改变公开接口或数据模型。

提交序列：test(m1-seat)新增有实际变异红证据的行为测试，
docs(docs)记录真实红绿与PIT复验。无需feat，因为原实现满足新增断言。
不以mock锁调用次数替代真实事务行为；不删除原测试、排除变异或降低80。

## 三处存活与真实红证据

核心基线PIT的M1抽样29变异，26 KILLED、3 SURVIVED。
存活全部是RoomClaimService.claim移除调用：

|原行|调用|新增测试可观察行为|独立移除调用后的实际失败|
|---|---|---|---|
|44|RoomBlockService.validateKey|错误来源/单号/操作与超长键HTTP400、INVALID_ARGUMENT、零业务副作用；合法键仍200|错误来源键实际200，断言expected400失败|
|45|RoomBlockRepository.lockSource|真实PG外部事务持7103同source/ref锁，pg_locks观察claim等待；提交后200、成功重放与唯一副作用|HTTP提前完成，必须等待锁断言失败|
|66|ReservationCreationRepository.lockRoom|真实PG外部事务持7102教室锁，观察claim等待；持锁事务写预约并提交后claim409，冲突回执重放不反转|HTTP提前完成，必须等待锁断言失败|

三个红探针各执行原新增测试3项，均恰好1项行为failure、0 error/skip，
Make退出2。探针只在仓库外复制src/main/java，精确删除一个存活调用；
原仓库源码不变，测试来源与SHA256均相同，原资源与真实PG/HTTP继续使用。
这属于等效调用移除验证；真实PIT复验另记，不能把探针冒称PIT报告。

外部证据：
- /private/tmp/csp-m1-claim-red-validate-key
- /private/tmp/csp-m1-claim-red-source-lock
- /private/tmp/csp-m1-claim-red-room-lock

每目录run.json保存baseline、移除调用、原源码及测试哈希、Make命令、
真实Surefire失败名称及message；test.log与target/surefire-reports保留原结果。
执行驱动/private/tmp/csp-m1-claim-mutation-proof.py只生成外部overlay，
所有Maven验证仍由Make test进入，不向外部真实用户发通知。

## 原实现绿与合入边界

test提交3b8f518，唯一业务路径新增文件：
services/m1-seat/src/test/java/com/fudan/csp/m1seat/RoomClaimBoundaryHttpTest.java。
新增3项先确认原实现绿，再逐一获得移除调用红证据；提交前复验新增3项
及原RoomClaimHttpTest6项，真实HTTP/JWT/PostgreSQL共9项，0失败/错误/跳过。
日志/private/tmp/csp-m1-claim-behavior-green.log。

正常Husky commitlint执行；Make check-commits的C01/02/03/04/08/09全绿，
check-fake-tests全绿；check-traceability通过但全仓测试覆盖率58%警告保留，
不能把这一警告包装为全仓覆盖充分。证据/private/tmp/csp-m1-claim-scope-checks.log。

复验入口（在合入该测试的工作树）：

```sh
export PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp
export DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
make test MVN='./mvnw -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp -Dapi.version=1.44 -pl services/m1-seat -Dtest=RoomClaimBoundaryHttpTest,RoomClaimHttpTest'
make check-commits check-fake-tests check-traceability \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

锁测试最多3秒轮询真实pg_locks；仅持锁连接提交后才允许claim继续，
不靠固定sleep判定业务赢家。持锁连接关闭回滚、线程池finally关闭，
源锁现有5秒lock_timeout仍保留。测试不宣称生产调度器或全预约并发已验收。

## 实际PIT复验已完成

报告/private/tmp/csp-m1-claim-pit-recheck-v2/report/index.html与mutations.xml，
严格summary.json为PASSED：29总变异、29 KILLED、0 SURVIVED，
NO_COVERAGE/TIMED_OUT/RUN_ERROR均0。Maven耗时3分23秒，退出0。
范围仍为原BookingTimePolicy与RoomClaimService两类、默认算子、
mutationThreshold80；只在原ReservationCreationHttpTest与RoomClaimHttpTest
上追加RoomClaimBoundaryHttpTest，没有删除原测试或排除变异。

XML中原44/45/66行移除校验/来源锁/房间锁三个变异均KILLED，
killingTest均为com.fudan.csp.m1seat.RoomClaimBoundaryHttpTest.full-class。
测试提交3b8f518、业务基线e172985、工具e704ca0；summary记录三者。
此前recheck首目录工具路径准备失败无PIT报告，不计为业务测试结果；
只读tests/quality工具symlink补齐后在新v2证据目录完整成功。

结论仅为上述两类本次抽样29/29，不能推及全M1或全仓100%。
主可合test 3b8f518与本docs增量，无router/Make接线或生产配置变更。
