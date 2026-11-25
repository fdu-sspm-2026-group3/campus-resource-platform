# REQ-D-005 教室时长初始化交付

2026-11-25。基线 `47e641ab595ecadbd95470ca4dd7d172b10e0bd9`，
分支 `feature/REQ-D-005-room-duration-init`。任务范围和预期序列见
[任务卡](53-room-duration-init-task.md)。主线程负责管理 UI、合入、云升级及真实初始化。
本分支不推送、不部署、不修改运行数据库；不改 seed、迁移、RBAC、Makefile 或 CI。

## 接口与事务

`POST /api/d/identity/v1/configs/{key}:initialize`，Bearer 登录态和
`Idempotency-Key` 必需，body 仅为 `{"value":60}` 等 JSON 整数。
key 由 `m2`、`.room.`、roomId、`.max-booking-minutes` 顺次连接，roomId 为无前导零的
正 int64；value 为 60～2147483647 分钟，拒绝小数、字符串和其他 namespace。
身份服务不拥有空间资源；配置本身不建立或证明教室存在，UI 应选择实际空间中的教室。

事务内先检查当前账号和 `SYSTEM_CONFIG_WRITE`，再取受保护回执；
旧 JWT 权限不替代当前授权。请求键锁保护回放，配置键锁保护不存在的行，
唯一键的 `ON CONFLICT DO NOTHING` 防止其他插入者造成覆盖或重复历史。
首次保存配置 version=1、操作人、old_value 为 SQL NULL 的历史，以及响应回执；
三者同事务提交后返回 201 和 ETag `"1"`。

相同调用者、端点、请求键及请求返回首次 201/body/ETag，即使后续 PUT 已改值。
相同请求键异体返回 409 `IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_BODY`；
已有配置没有匹配回执时返回 409 `CONFLICT`，相同 value 也不覆盖。
失败不留下成功回执。普通 PUT 缺失键继续返回 404 `CONFIG_KEY_NOT_FOUND`。
现有修改入口、初始化入口、不同调用者和不同配置路径的回执互相隔离。

## 提交与真实红绿

| 提交 | 内容与证据 |
| --- | --- |
| `2116c96` | 先登记任务、边界、方案及预期序列 |
| 主 `26b11d3` → 本树 `cb767d2` | cherry-pick 主提供的新增契约；本代理没有再编辑契约 |
| `c31e82e` | 独立真实 HTTP socket/PG 测试，37 Failure、0 Error/Skipped；缺少 POST 时实际返回 500 |
| `b47a286` | 仅三个 Config 类，69 行新增、1 行删除；原37项不改转绿，含原PUT/当前权限共66项全绿 |

测试没有外层事务，HTTP 请求负责真实提交与回滚。仅清理自己的
Testcontainers PostgreSQL。覆盖首次历史/操作者、两端范围、namespace/body/header
拒绝、稳定回放、权限撤销/新授予/停用/删除、同键同体/异体及不同键并发、
历史和回执触发真实 PG 写失败后整事务回滚并使用原请求键恢复。

日志：

- `/private/tmp/csp-room-init-red.log`：37 Failure，0 Error/Skipped。
- `/private/tmp/csp-room-init-green.log`：66项通过。
- `/private/tmp/csp-room-init-affected-green.log`：22项既有秘密文件/凭据测试通过。
- `/private/tmp/csp-room-init-full-green.log`：identity 模块227项，0 Failure/Error/Skipped，
  Maven verify、打包和 failsafe 完成，BUILD SUCCESS；耗时2分21秒。
- `/private/tmp/csp-room-init-field-diff.log`：相对固定基线仅身份契约，0 breaking、0 unsupported。
- `/private/tmp/csp-room-init-commits.log`：C-01/02/03/04/08/09 六项通过。
- `/private/tmp/csp-room-init-check-final.log`：完整静态检查补齐 Docker 环境后执行；
  文档提交时仍在工具尾项，不先记为全绿。跨库、伪测试与字段diff已分别通过。

## 复验命令与环境

```sh
PATH=/opt/homebrew/opt/openjdk@17/bin:/opt/homebrew/bin:$PATH \
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
TMPDIR=/private/tmp DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock \
PYTHON=/private/tmp/csp-workflow-tools/bin/python \
make it PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  MVN='./mvnw -pl services/d-identity -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'

PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp \
DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock \
make check PYTHON=/private/tmp/csp-workflow-tools/bin/python

PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp \
make contract-schema-diff PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  CONTRACT_SCHEMA_BASE=47e641a

PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp make check-commits
```

早两次全量使用默认或仅 java.io.tmpdir 时，既有秘密测试的 JUnit 目录经过
macOS `/var` symlink，被正确拒绝；这些失败不算通过，也没有修改测试或秘密策略。
正确运行需同时指定 fork 的 argLine 和 JUnit tempdir.basedir。
最初 make check 只在环境设置 PYTHON，被 Makefile 自有变量覆盖成无 PyYAML 的
系统 Python，旧 smoke 分类3项失败；改为上述命令行 PYTHON 后重新执行。
不添加依赖、不修改 runner，不把准备错误计为初始化业务失败。
随后一次 check 的真实 Docker 构建缺少 DOCKER_HOST，尝试默认
`/var/run/docker.sock` 失败；补齐上述环境复验，不修改构建测试。

## 合入与云验收

主已持有 `26b11d3`，无需重复复制或覆盖整份契约。
可 merge 本分支 HEAD 保留红绿，或按 `2116c96`、`c31e82e`、`b47a286` 及
最终文档提交 cherry-pick；主既有 seed/RBAC/契约扩展由主保持。
初始化路由由 Controller 自动注册，无额外 router/Make/CI 接线。
主 UI 使用当前 `SYSTEM_CONFIG_WRITE` 和稳定意图键，201刷新，409提示已有配置，
403重新检查权限；不得自动初始化其他 namespace。

尚未执行云端升级、真实教室初始化或后续 M2 业务链；模块验证不替代全栈
make verify、云验收或人工准出。签名秘密、回执秘密与登录凭据不进入提交。
