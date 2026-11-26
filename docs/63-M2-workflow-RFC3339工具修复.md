# M2 workflow RFC3339 工具修复

REQ-X-011、REQ-M2-005、REQ-M2-009。独立工作树
`/private/tmp/csp-workflow-rfc3339`，分支
`feature/REQ-X-011-workflow-rfc3339`，基线主 `f8d4885`。
用户持续授权小范围工具 red → fix → docs、正常hooks及feature push。
仅改tests/e2e工具及回归测试，本篇记录；不改shared、服务、schema或部署。

## 真实诊断

v044运行SHA `ce9b6eba87f9b72cea5b4b385e53e5b5094f4315`。
只读现有M2 timeline和Didentity audit，booking6、record27的
occurredAt均为 `2026-11-25T21:35:36.535529Z`。
Python3.10.12在原workflow_http.py audit_projection第282行
datetime.fromisoformat抛ValueError。该值符合既有date-time契约。

私有诊断 `/var/lib/csp/test/m2-v044-rfc3339-diag/`：
timestamps.json及traceback.txt。未重复业务调用、写rules或改库；
诊断共享锁已释放。

## 提交和验证

`e06d338`：loopback真实HTTP红测试，覆盖实际Z值、正负offset、
0到9位及18位小数精度，同一瞬间精确相等，submicrosecond不同必须拒绝，
deadline微秒及更小残余保持正负。
原本机24项为3 failures/1 error；云Python3.10.12三项为5 errors。
日志/private/tmp/csp-rfc3339-red-local.log及私有python310-red.log。

`4132747`：workflow七处datetime用途统一为Fraction秒；
年月日/时间仍严格校验，offset换算到UTC，全部小数精度保留。
audit和block区间以精确分数比较，不截断到微秒。
deadline以精确剩余秒计算，仅在monotonic轮询预算处转为float，
最终到期由真实服务详情确认；两处HH:MM开放窗口解析保持。

原完整脚本24/24绿，/private/tmp/csp-rfc3339-green-local.log。
云Python3.10.12外部复制工具，仅三项回归3/3绿，13.058秒，
私有python310-green.log。没有安装新依赖或重复全仓测试。
测试和fix各一scope(repo)正常提交，源码改动小于400行。

## 接线和限制

既有make test-approval-script自动发现新增RFC3339回归测试，
无需改Make或添加依赖。仅工具更新，无需重建六服务业务镜像。
主整合后更新云工具文件，并按固定实际业务candidate重新执行验收。
本次24绿/3绿是客户端工具验证，不声称v044云M2审批链通过。
既有生产者date-time契约及schema未修改，不弱化字段或时间比较断言。
