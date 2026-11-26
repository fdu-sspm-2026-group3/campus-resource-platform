# D-space 管理交付与主代理接线

日期：2026-11-25。基线 d9d7abd，分支 feature/REQ-D-008-space-management，
工作区 /private/tmp/csp-closeout-space。仅本地正常 Husky 提交，无部署、推送或新代理。
正文列出的通过只针对已执行范围，不代表非作者验收、上线或完整业务链路通过。

## 已交付

既有v1四操作：PUT rooms/{id}、DELETE rooms/{id}、POST rooms/{id}/seats:batch、
PUT seats/{id}。新增v2校级管理、完整周规则/日期例外读取与维护、真实管理页面。
全部写入本地验签并实时向identity本人authorize验证SPACE_ADMIN，先于幂等回放；
权限撤销403，身份失败401，无法确认权限503，不落库。
前后主数据/规则、响应回执及审计outbox在同一PG事务保存，沿用已有审计投递器。

同体重放返回首次响应；异体/异资源同操作同键409。键按操作者和操作隔离，
v1/v2操作分别隔离；幂等不跨版本去重，调用者必须固定版本和一次意图的键。
更新座位、登记、规则和注销共享所属room锁；跨教室全局号由PG唯一登记表保护。
座位启停不等于注销；教室有有效启用座位时不能注销，注销软删除并保留历史。

## 主代理API接线

管理页面已在原 `/admin/seat` Index.vue；无需新增router/layout，沿用SPACE_ADMIN策略。
没有修改router、layout、Makefile、identity、M1/M2/M3或现有公共docs。

管理客户端base：`/api/d/space/v2`，支持rooms增改查注销、rooms/{id}/availability、
rooms/{id}/seats及seats:batch、seats/{id}修改、rooms/{id}/opening-rules全量读取。
v2允许新校级 `departmentId=null + visibility=CAMPUS`；DEPARTMENT必须正整数院系。
既有v1可见教室不能通过更新改为空院系（409），避免让旧消费方的既有资源消失。
校级新教室仅v2可见；v1保留整数响应和房间内旧号。

**M1/M2/M3消费base切换：`/api/d/space/v2/consumer`。**
单独允许null但仍读v1不足以找到新校级教室；客户端和配置都需使用消费前缀。

| 方法及相对路径 | 内容 |
|---|---|
| GET /rooms?departmentId=&visibility=&active= | 教室筛选；不指定则全量；院系筛选精确匹配 |
| GET /rooms/{roomId} | 含校级详情，null仅CAMPUS有效 |
| GET /rooms/{roomId}/seats?powerSocketType=&active= | 座位列表，稳定seatId/roomId |
| GET /seats/{seatId} | 座位详情，包括父教室有效性 |
| GET /seats?seatIds=1,2 | 1–100个不同正整数；升序；任一缺失整批404；一致快照 |
| GET /rooms/{roomId}/open-windows?date=2026-11-30 | 共享原单日解析，例外覆盖、24:00、上海时区 |

消费者seatNo优先已登记全局号，否则旧编号；另返legacySeatNo和globalNumberRegistered。
false表示编号仍只在房间内唯一，不应拒绝旧座位或错误声称全局登记完成。
关联必须用稳定ID。座位主数据不判断预约/维修冲突；M1仍负责最终可预约判定。
教室查询不替代业务服务的用户可见性或权限校验。

契约把v2路径作为同一YAML的新增路径，并设置path-level servers=/api/d/space。
当前通用冒烟脚本固定v1 base、不能解析servers，主代理需适配后才能探测这些新路径；
不得把错误拼出的 `/api/d/space/v1/v2/...` 结果当服务失败。
公共docs/02、烟测PENDING清单和跨模块客户端由主代理统一接，不在本分支写集。

## 编号迁移边界

新增V5；V1–V4与旧repeatable种子没有变动。旧9座位种子包含A01三条、
A02三条、A03两条、A04一条。V4含种子库升级：重号盘点3组，8座位待登记，A04同号登记。
V5明确拒绝自动把重号转成全局号，保留原编号；view `space_global_number_inventory`
返回seat_no、seat_count、seat_ids。管理员通过v2编辑明确登记新全局号，不静默改号。
空库种子在V5后执行，种子全局号仍空，管理页显示“待登记全局编号”。

全局保留表中已登记编号在注销或改号后不复用，PG唯一保护并发。
**v1仍允许跨房间重复旧号；全局唯一只覆盖已登记v2编号，不能整体声称全局唯一完成。**
若要全部关闭REQ-D-008，需决定v1过渡期终止/旧号登记准出，盘点并明确授权逐座位分配。
本轮没有擅自破坏v1写入，没有伪造全部数据登记或全链准出。

## 验证证据

| 范围 | 实际证据 |
|---|---|
| 管理初始红 | 84d36a4：8项8Failure/0Error/Skip，旧权限门槛403 |
| 管理绿 | 8de791b：8项原断言通过；正确权限在57491f8/8beaf4a/13b78a6更正 |
| 边界红 | 86af802：4项2Failure/0Error，重复迁移约束缺失、规则审计缺失 |
| 边界绿 | 371b8f2/0b11901/1f807a0后12项0Failure/0Error/Skip |
| 不同键并发 | 3fa251e：3项全绿，跨教室不同幂等键抢同全局号，实际一201一409 |
| 消费红 | 1964cb5：3项3Failure/0Error/Skip，路由404 |
| 消费绿 | b3973f0：新增3+旧查询17共20项全绿 |
| 网页 | 161dd93：7失败（模型不存在）；6869dfa后7绿；41ac683新增空输入1红，9212a36后9绿 |
| 类型/构建 | make check-web与make build-web实际退出0；之后共享依赖受并行安装影响，不再安装或重跑build |
| 综合验证 | 38427f0时make verify退出0，D-space128项全绿；运行时烟测5警告、非严格通过，不计完整联调 |
| 最终后端 | 3fa251e时make test实际退出0，D-space131项0Failure/0Error/Skip，包含新消费查询 |
| 最终静态/提交 | d7b09b3时make check-contract和check-commits退出0；C01/02/03/04/08/09均过；YAML解析及所有本地ref解析通过 |
| UCG Quick | 一轮执行，退出0但空findings、所有规则unconfirmed，无有效Manifest，不称通过；自动AGENTS追加已恢复 |

如实纠正提交正文的提前统计：86af802正文误记1失败，实为2；
0b11901正文误记12绿，合跑实为3个夹具容器停止失败；
5b1f676正文误记12绿，实为缺注解导入编译错误；1f807a0补导入后实际12绿。
消费列表IntNode/LongNode比较准备误判在786dd97修正，目标ID和原路由红证据不变。
全量最初128项有1次审计timeout失败，单项及随后make verify均通过；
未把负载/夹具时序根因宣称为专项修复，不弱化既有断言。

原始日志位于仓库外/private/tmp/csp-space-*.log；关键：
red、green、boundary-red、boundary-green3、cross-key、consumer-red、consumer-green2、
web-boundary-red、web-boundary-green、verify、final-all；审查json/stderr也留仓库外。

## 验证入口与环境

主代理include `services/d-space/space-tools.mk`，再把test-web-space加入check/CI；
Makefile未修改。当前可直接：

```sh
make -f Makefile -f services/d-space/space-tools.mk test-web-space
make test MVN='./mvnw -pl services/d-space -am -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'
make verify MVN='./mvnw -pl services/d-space -am -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp' PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

环境：PATH=/opt/homebrew/bin:$PATH、TMPDIR=/private/tmp、
DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock、
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home。
复用normal hooks，node_modules/.husky生成物不入库。
共享web依赖正由主代理改为独立deps，当前不运行共享npm ci或安装段。

服务：D_IDENTITY_JWKS_URI、D_IDENTITY_BASE_URL（默认内部identity/v1）；
实时authorize使用用户原Bearer、本人subjectId、SPACE_ADMIN，不需要额外权限码。
审计使用D_SPACE_AUDIT_TOKEN注册d-space服务凭证（当前AUDIT_SUBMIT）；
既有D_SPACE_AUDIT_SCHEDULING_ENABLED/POLL_MS/RETRY_SECONDS沿用，无新增配置。
网页VITE_API_TARGET沿用现有网关代理；无需改HTTP公共客户端。

## 尚未验收

消费客户端实际切换、真实identity权限撤销/审计联调、部署、跨模块预约/工单整链、
浏览器375px实测、非作者审查/人工准出未执行。当前CSS支持换行和窄屏输入，
但Node Vue行为与构建不能替代浏览器尺寸验收。
主代理负责公共契约说明、烟测servers适配、服务环境接入和Make/CI接线。
全部校级新资源能被新消费API读取，仍不能声称所有旧客户端已完成切换。

候选源码与验证入口HEAD：d7b09b3。管理页面代码6869dfa/9212a36，消费接口b3973f0，
迁移最终修正371b8f2；完整可合入序列为d9d7abd之后本分支的全部提交，保留红绿顺序。
文档提交不改变源码，最终文档SHA由交付回复给出。
