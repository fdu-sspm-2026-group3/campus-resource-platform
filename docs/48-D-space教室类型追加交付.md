# D-space 教室类型追加交付

日期：2026-11-25。基线 f5295fa；工作树 /private/tmp/csp-closeout-space，
分支 feature/REQ-D-008-space-management。用户授权调整优先级，六库迁移验收暂后置。
ADR 候选：01-ADR-0019-教室类型主数据与审批规则消费.md，待跨模块人工评审。
本次不改 M2、router/layout、共享 Makefile、identity、旧迁移或现有公共文档。

**最早可增量合入代码 SHA：561cb5a；范围 f5295fa..561cb5a。**
包含 ADR、契约、真实红测试、V6、后端、管理API类型和Vue维护页面。

## 行为与接线

V6 新增 `room_type VARCHAR(40) NOT NULL DEFAULT 'GENERAL'`，并约束
`^[A-Z][A-Z0-9_]{0,39}$`。旧教室明确存为 GENERAL，种子和未指定类型的新教室
使用数据库默认值；消费端无需猜测。类型是自由业务标识，不冻结枚举。

| 路径 | 类型行为 |
|---|---|
| POST /api/d/space/v2/rooms | 可选 roomType；省略存 GENERAL |
| PUT /api/d/space/v2/rooms/{id} | 可选 roomType；省略保留，提供则替换 |
| GET /api/d/space/v2/rooms 与 /rooms/{id} | 返回持久化 roomType |
| GET /api/d/space/v2/consumer/rooms 与 /rooms/{id} | 返回持久化 type，值与 roomType 一致 |

请求显式 null、空串、空白、小写、非法标识或超过40字返回 INVALID_ARGUMENT。
新增字段在契约中可选以兼容旧响应，当前新实现总返回持久值。
v1 不新增 type/roomType、不接受类型维护；v1 更新不会覆盖已维护类型。
已保存旧幂等回执仍原体重放，因此升级前的管理回执可能没有 roomType。
类型变更与主数据、回执、审计 outbox 同一事务，使用当前 SPACE_ADMIN 授权。

管理端原 /admin/seat 页面已提供类型输入、列表显示及真实创建/修改请求。
新建默认 GENERAL；编辑以服务返回值为准。旧响应缺少字段时不沿用另一教室的
类型、不猜默认值写回；未修改时省略，主动填写类型可补全。
非法值在页面模型中拦截；后端及 PG 仍独立校验。

主代理 M2 使用 consumer 详情中的 `type`，ApprovalRuleSelector 原有精确匹配
即可读取 GENERAL/LAB/LECTURE_HALL 等类型；需完成客户端消费前缀接线和联合
多级审批链验证。本轮只验证 D-space 类型到 HTTP 消费响应，未执行 M2 全链。
无新 router 接线。独立 `services/d-space/space-tools.mk` 已加入类型测试，
主代理可 include 到主 Make/CI；公共 docs/02 由主代理统一接。

座位编号语义不变：consumer seatNo 优先已登记全局号，否则返回 legacy 号，
并带 legacySeatNo/globalNumberRegistered；v2 新座位登记后学生与管理显示一致。
v1 仍能制造跨教室旧号重复，全局唯一仅覆盖已登记 v2 编号，不能称整体完成。
既有9座位种子 A01×3/A02×3/A03×2/A04×1，V5 盘点3组重号并拒绝自动重编号。

## 分段提交与实际验证

| 提交 | 证据 |
|---|---|
| d2ab2d9 | ADR 候选，解释跨模块选择与备选 |
| 0e409da | 新增可选管理 roomType / consumer type；make check-contract 退出0 |
| 80065ed | 真实 PG/HTTP 新增4项红：3 Failure、1缺列 Error、0 Skip |
| d922254 | 真实 Vue 11项：原9通过、新2失败；无 GENERAL、非法类型仍发送 |
| eb216fb | 独立 V6；真实 PG V5升级及 Flyway 再次执行1项通过，维护 LAB 保留 |
| 16b0b9a | 后端实现；管理/并发/迁移/消费套件19项全绿，新增4项全部转绿 |
| b46763c | 独立 web-shared API 类型 |
| 561cb5a | Vue 11/11、make check-web 退出0 |

561cb5a 后执行现有 make verify，退出0：D-space 全量135项，0 Failure/Error/Skip，
静态与提交 C01/02/03/04/08/09 通过。现有运行时烟测2通过5警告，38个鉴权
拒绝/非预期接口不计通过；非严格总结果不是完整联调。M3 Vue套件退出时输出
一次 esbuild canceled，但10测试通过、0取消，整体 make verify 退出0。
遵循主代理要求不为既有 smoke 警告再次运行整仓 ct。

UCG Quick 一轮退出0，空 findings、所有规则 unconfirmed、无有效 Manifest，
没有有效审查结论，不称通过；AGENTS 与 f5295fa 完全一致，未留下自动变动。
未运行 build-web 的共享安装段，未安装或清理共享依赖；未部署、未 push。
所有提交正常 Husky，单 scope、每块有效变更小于400行。

## 验证入口与剩余

```sh
export PATH=/opt/homebrew/bin:$PATH
export TMPDIR=/private/tmp
export DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
make -f Makefile -f services/d-space/space-tools.mk test-space-management
make -f Makefile -f services/d-space/space-tools.mk test-web-space
make check-web
make test MVN='./mvnw -pl services/d-space -am -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'
make verify MVN='./mvnw -pl services/d-space -am -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp' PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

日志留仓库外 `/private/tmp/csp-space-type-{red,green,migration,web-red,web-green,
check-web,verify}.log`，审查输出 `csp-space-type-ucg.json/.err`。
剩余：主代理消费接线、test镜像构建与 M2 多级联合验证、ADR评审、全量旧号登记
准出、六库迁移验收。迁移工具 worktree `/private/tmp/csp-migration-acceptance`
仅有未提交新测试与独立mk、4项缺实现的真实红结果；尚无六库验收实现或通过证据。
