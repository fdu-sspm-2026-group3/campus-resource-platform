# 设备日码真实HTTP验收任务卡

REQ-M1-005、REQ-D-002、REQ-X-008。用户授权连续完成；范围仅追加
`tests/e2e` 工具及说明，不改业务、契约、共享Make或infra。
基线 `45680bd73976d6078ad86fc60967744f017f9966`；
分支 `feature/REQ-M1-005-device-http`。

遵循已接受ADR-0004及M1契约。离线issue/rotate/revoke只生成配置，
设备摘要在M1启动时加载，必须由主线程显式应用配置及重启。
离线rotate更换设备凭证，同日的日码不变；旧日码失效只能通过
Asia/Shanghai真实跨日验收，没有手动轮换日码的公共API。

采用可恢复分阶段HTTP工具：plan→prepare→checkin→rotate→rollover→revoke。
未到预约开始或跨日触发点返回PENDING/nextAt，不长sleep、不改Clock/DB。
旧日码拒绝用当天新建的真实本人预约及新幂等键，避免旧签到回执
绕过编码校验。正常签到验证同键回执以及新键重复签到的原checkedInAt。
工具从真实登录、/me、authorize和available-seats取得身份及资源。

备选是工具自动发行和部署设备配置，会越过本次工具范围且耦合云环境；
因此主线程沿用既有离线Make入口及部署方式，工具只通过公共HTTP验收。
凭证快照和状态仅存仓库外私有文件，控制台不输出JWT、设备token或日码。

预期提交：

1 `docs(repo)`：本任务卡及契约限制。
2 `test(repo)`：独立mk和真实socket/子进程红测试，先证明工具缺失；
   身份隔离、回执、设备轮换/撤销、跨日旧码、未到点、故障恢复及私密输出。
3 `feat(repo)`：最小工具实现，单提交≤400行；仅工具及HTTP边界，
   不伪造JWT、业务行、审计事件或测试环境Clock。
4 `docs(repo)`：填写红绿证据、可合SHA、私有参数和实际未执行项。

本轮运行工具unit；云真实身份/M1/设备配置验收由主线程在test就绪后执行。

## 私有参数与实际阶段

0700仓库外目录保存0600 settings/state，device为既有离线工具输出的
64位十六进制Bearer文本文件，不能填JWT或猜测设备/用户ID。
下面ID、账号和地址都是占位示意，须换为真实可见的test资源。

```json
{
  "environment": "test",
  "testDeviceExclusive": true,
  "roomId": 7,
  "wrongRoomId": 8,
  "urls": {
    "identity": "http://127.0.0.1:28084/api/d/identity/v1",
    "m1": "http://127.0.0.1:28081/api/m1/v1"
  },
  "student": {"username": "PRIVATE", "password": "PRIVATE"},
  "other": {"username": "OTHER_PRIVATE", "password": "PRIVATE"},
  "deviceTokenFile": "/private/tmp/checkin-http-private/device"
}
```

URL可配置端口/HTTPS域名，HTTP仅接受回环地址。两个用户必须不同且当前
authorize为SEAT_BOOK；身份来自真实登录JWT和/me，设备凭证只发M1取码端点。
wrongRoomId须为另一个真实可见教室，以验证设备不可跨教室取码。
seatId可选，省略时从实际available-seats选择；无可用资源直接失败。
timeFrom可选，省略时规划至少5分钟后的整点，预约时长1小时。
rolloverTimeFrom可选，默认该预约次日上海00:00，可显式选次日开放整点；
若跨日零点教室未开放，使用真实开放的整点，不修改D-space规则。
本工具不写在线宽限配置；checkin须在真实checkinDeadline前运行。
建议正常签到后当日rotate；跨日rollover需在次日目标整点及时执行，
尚未建预约时也在timeTo前检查，错过窗口失败，不事后回填。

```bash
make -f tests/e2e/checkin_device_http.mk test-checkin-http-tools \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python

make -f tests/e2e/checkin_device_http.mk checkin-http-plan \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  CHECKIN_HTTP_SETTINGS_FILE=/private/tmp/checkin-http-private/settings \
  CHECKIN_HTTP_STATE_FILE=/private/tmp/checkin-http-private/state
```

实际沿用plan参数换目标：

| 目标 | 前提及真实证据 |
|---|---|
| checkin-http-prepare | 主线程已issue并应用设备摘要；真实JWT不可取码、匿名401、错教室403；同日取码稳定；本人真实预约创建/重放 |
| checkin-http-checkin | 到timeFrom且未到checkinDeadline；他人404、设备token签到401；本人签到及原键回执、新键原时间、异体原键409 |
| checkin-http-rotate | 同日主线程离线rotate并显式应用摘要/重启；同路径device已换新值；旧设备401、新设备200、原日码保持 |
| checkin-http-rollover | 次日目标整点且新设备仍有效；新日码不同，在新的真实本人预约用独立键拒旧码409/CHECKIN_CODE_INVALID，再用新码签到 |
| checkin-http-revoke | 主线程离线revoke并应用摘要/重启；已快照的新旧设备均401；不需要已删除的device文件 |
| checkin-http-cleanup | 公共取消API清理本工具RESERVED/CHECKED_IN预约；不恢复设备摘要、删除审计或违约 |

先revoke可立即取得401证据，但不会标记全量PASSED；若之后恢复设备做
rollover，工具观察到有效设备会清除旧撤销证据，须再次撤销并重验。
早期checkin/rollover输出PENDING/nextAt、退出75（Make退出2），无需长sleep。
各HTTP连接/读超时1/3秒，GET和有幂等键写最多2次重试；未知应答复用原key/trace。
只有checkin/rotate/rollover/revoke四种证据均在才PASSED；cleanup不补造缺失证据。
已完成证据持久化到state，JWT不入state，设备及日码快照仅私有state保存，
控制台只输出阶段、计划与完成项。settings资源/URL/时间摘要变化则拒绝复用旧state。

设备配置接线仍沿用：

```bash
make -f scripts/checkin-device-tools.mk checkin-device-issue \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  CHECKIN_ROOM_ID=7 CHECKIN_OPERATION_ID=PRIVATE_ISSUE_KEY \
  CHECKIN_BEARER_FILE=/private/tmp/checkin-http-private/device \
  CHECKIN_HASHES_FILE=/private/tmp/checkin-http-private/hashes \
  CHECKIN_STATE_FILE=/private/tmp/checkin-http-private/issuer-state
```

换目标checkin-device-rotate/revoke及新的operation ID，原键仅用于原动作重放。
主线程通过已有部署方式应用hashes至M1_CHECKIN_DEVICE_HASHES并重启M1；
工具不会部署，不能以离线文件改变代替服务器已生效的HTTP401/200证据。
M1自身依赖identity/JWKS及既有配置token应就绪，未配置设备摘要会直接401。
共享Make未改，主线程可直接用独立mk，不需要include。

## 实际验证与交付

提交顺序：`c76c62a`任务卡→`e64bb90`真实红测试→`192df68`工具实现→
`7c910e9`边界红→`0be627c`修复→`dd699e8`实际CLI边界。
初红10项均因缺工具ModuleNotFoundError；实现后10/10。
边界红14项中3Failure/0Error，分别缺异体原键409检查、恢复设备未清旧撤销
证据、迟到跨日先建预约；修复后14/14，新增真实CLI后15/15。
最大提交351行，仅tests/e2e；正常hooks，无业务/主Make/infra修改。

Make实跑：新HTTP工具15/15，已合离线工具6/6，旧seat工具19/19；
精确基线六项提交门禁全绿，diff --check通过。
日志：`/private/tmp/csp-device-http-red.log`、
`csp-device-http-boundary-red.log`、`csp-device-http-final-tools.log`、
`csp-device-http-offline-regression.log`、`csp-device-http-seat-regression.log`。
这些是工具真实socket/子进程回归，不代替真实云Java/PostgreSQL验收。
本轮仅新增Python工具/Markdown/mk，无前端或Go修改，UCG不触发；
无需重跑无变更的业务审计/Maven/Vue，不重装共享deps。
未运行真实云设备配置、本人签到及自然跨日；由主线程接上述阶段，
不push、部署或派代理。
