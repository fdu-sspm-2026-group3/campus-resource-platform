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
2 `test(repo)`：真实父 `make test-identity-tools ENV=test` 且环境前缀注入 test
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

## 实际交付与证据

提交顺序：`b9c05c5` 任务卡 → `1002a02` 父入口红回归 →
`177d6d8` 测试传输修正、有效红 → `8a97050` 夹具隔离修复 → 本文最终记录。
实现仅增加4行：在夹具环境副本清理 `MAKEFLAGS/MFLAGS/MAKELEVEL/MAKEOVERRIDES`
和 `COMPOSE_FILES/ENV_FILE/ENV`。原 Make、生产脚本、安全拒绝、Compose 文件
及实际运行配置均未改变；既有 overlay 用例在清理后主动注入自己的配置。

| 阶段 | 实际结果 | 独立日志 |
| --- | --- | --- |
| 有效父 test/export 红 | 外层34项5Failure；嵌套34项4Failure；均0Error，Make exit2 | `04-corrected-parent-red.log` |
| 修复后父 test/export | 原32项及新增2项全绿，0Failure/Error/Skip，Make exit0，42.97秒 | `05-corrected-parent-green.log` |
| 提交后默认 dev | 相同34项全绿，Make exit0，42.41秒 | `06-default-tools-green.log` |
| 既有scope门禁 | 契约3/3、跨库2/2、伪测试7/7、提交6/6；总体exit0 | `07-scope-gates.log` |

门禁原命令为现有 `make check-contract check-cross-db check-fake-tests
check-traceability check-commits`。追踪矩阵是2通过/1警告，基线测试覆盖60/102
（58%），不是本增量全需求验收；没有删除或绕过该警告。提交检查范围为
`origin/main..8a97050` 共849提交，最终文档通过正常Husky并另核新增分支范围。

有效红的四处是原默认成功、显式清空token、M2/M3单消费者重建断言；
新增父入口断言传播嵌套套件的真实非零退出。修复后成功路径全部恢复。
显式错环境仍为非零/`INVALID_COMPOSE_CONFIG` 且无Docker调用，生产审批、
world-readable秘密文件、token不一致、选定消费者和两种显式 overlay 均保持绿。

准备失败没有覆盖或冒充有效红：`01-parent-test-red.log` 使用更强命令行注入；
`02-parent-export-red.log` 改为本次实际父export；二者嵌套套件错误地继承外层
Docker stub PATH，产生8个JSON解析Error。`03-parent-export-green.log` 的原四处
已绿，但同一嵌套准备错误使父入口仍失败。`177d6d8` 恢复调用者PATH并移除
夹具修复后才得到上述 `04` 有效红，随后重加原4行修复得到 `05` 绿。
早期对外描述的“0Error”只对应外层汇总，不能代表嵌套套件；以本节更正。

本次可复用的现有入口：

```bash
COMPOSE_FILES='-f infra/compose/docker-compose.base.yml -f infra/compose/docker-compose.test.yml' \
make test-identity-tools ENV=test PYTHON=/private/tmp/csp-workflow-tools/bin/python
make test-identity-tools PYTHON=/private/tmp/csp-workflow-tools/bin/python
```

完整工具套件保留原回环HTTP和真实 `docker compose config` 渲染；只有Apply
用例把Docker可执行文件换为调用捕获，不是真实业务重建或服务验收。
本轮不执行云调用、Java测试、部署或whole verify，不移动v046 tag。
命令行显式 `make ... COMPOSE_FILES=...` 经 `MAKEFLAGS` 传播的更强场景还影响
`test_identity_credentials.py` 的既有环境overlay夹具；不在授权文件范围，
因此未修改，也不宣称该更强完整套件已绿。实际主 `check ENV=test` 的父export
问题已由本增量覆盖。

## 新任务卡 TASK-P-014-CLOUD-MAVEN-FIXTURE

- 需求：REQ-P-014/013/032；docs/10 R-12 门禁支撑的下一独立增量。
- 基线：IdentityApply已合入的 `b961aa26c5a16391b35357ecc8d925678db7054e`。
- 分支/工作树：`feature/REQ-P-014-cloud-maven-fixture`，
  `/private/tmp/csp-cloud-maven-fixture`；不修改主冻结树。
- 仅允许 `infra/tests/test_cloud_maven.py` 和本74文档续记。
- 不改产品、安全校验、Make目标、Compose、运行配置或v046 tag。
- 不跑Java、云、构建、部署，不引入依赖；正常Husky，每提交不超过400行。

主整合日志 `/private/tmp/csp-v046-fixture-integrated-check.log` 已保留：原34项
Identity通过；云Maven原6项出现2个子断言失败、0Error。父命令行 `ENV=test`
经 `MAKEFLAGS` 传播，覆盖夹具 `invoke(ENV="prod")` 的进程环境，实际仍选test，
误生成夹具自身settings；后续ROOT/settings路径拒绝用例因先前文件残留连带失败。
原 `cloud_maven.prepare` 的test-only校验没有改变，不将此夹具污染记为产品安全失效。

选择A：在 `CloudMavenTest.setUp` 构造环境副本时移除
`MAKEFLAGS/MFLAGS/MAKELEVEL/MAKEOVERRIDES`，保留夹具明确配置和
`invoke(**changes)` 的每个显式覆盖。备选B：把覆盖全部翻译为Make命令行参数，
会改变测试原本的环境注入边界，且不必要，因此不采用。

新提交序列：本任务docs → 新真实父Make回归test（先红）→ 仅夹具隔离fix →
实际验收docs。父回归调用现有 `make test-cloud-maven ENV=test`，递归标记分支
断言真实父ENV及MAKEFLAGS命令行传播，随后原6项仍全部执行，不跳过用例。
红测必须复现prod错误成功及文件残留；修复后原6项+新父入口全绿，prod仍被
`MAVEN_TEST_ONLY`拒绝、无settings写入。原Make/Compose渲染真实执行，没有网络
下载或部署，也不mock被测校验。
证据目录 `/private/tmp/csp-cloud-maven-fixture-evidence-20261126`，每阶段独立日志。

### 云Maven增量实际交付

新任务链：`d75208f` 任务docs → `64aabb6` 有效红test → `832aea4` 最小fix →
本节最终docs。测试提交早于夹具修复，未混入产品或迁移；正常Husky、单scope。
修复仅增加3行，清理 `CloudMavenTest` 环境副本的4个Make控制变量。
原生产、安全及Make实现没有修改，原每项显式环境覆盖保持。

| 阶段 | 实际结果 | 私有独立日志 |
| --- | --- | --- |
| 真实父Make `ENV=test` 红 | 外层7项3Failure；嵌套7项2Failure；均0Error/Skip，exit2，7.25秒 | `01-parent-test-red.log` |
| 同父入口绿 | 原6项+新1项全绿，exit0，7.30秒 | `02-parent-test-green.log` |
| 提交后默认入口绿 | 同7项全绿，exit0，7.15秒 | `03-default-green.log` |

prod子用例仍必须非零并包含 `MAVEN_TEST_ONLY`，自身settings不存在；下一
ROOT/settings路径用例继续独立拒绝且无文件残留。原镜像上下文、秘密文件权限、
XML改动/软链接、可信URL/超时和CI映射断言未删除或弱化。
父入口子套件标记只避免递归，再断言真实父ENV与MAKEFLAGS；原6项仍完整执行。
只使用现有入口 `make test-cloud-maven ENV=test
PYTHON=/private/tmp/csp-workflow-tools/bin/python` 及默认入口，无新Make框架。
本轮未执行Java、云HTTP、下载、构建或部署，没有移动v046 tag。
最终提交门禁及主最新HEAD的merge-tree原始输出另存同私有证据目录。
