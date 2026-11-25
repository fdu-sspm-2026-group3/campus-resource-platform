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
