# Identity 配置 date-time 误报调查与 Python 3.10 修复

2026-11-26，REQ-D-005 / REQ-X-013。独立树
`/private/tmp/csp-identity-datetime`，
`feature/REQ-D-005-config-datetime-validation`，固定基线 `a3668f3`。
用户授权调查新候选并最小修复，不改UI、共享业务、契约或旧部署。
主 `cbe5251` 相比 `a3668f3` 的 identity 源码、契约和 validation.py 无差异。

## 事实与根因

旧云六服务仍为 `7291b12`。配置列表 HTTP200 被 runtime 判
`$/items/0/updatedAt FORMAT`，实际字段为
`2026-11-25T21:04:23.62992+08:00`。
这符合 RFC3339：T分隔、必需秒、五位小数及明确时区偏移。
不是数据库返回空格、缺时区、零秒或精度丢失。

云runner Python3.10.12 的 datetime.fromisoformat 原生只接受三或六位
小数；五位、单一位及九位均 ValueError。Python3.12接受这些值。
生产schema校验先严格正则，再调用fromisoformat，第二步造成版本相关误拒。
原format契约没错，不通过改契约、补数据库小数或改业务序列化来消除误报。

固定候选Spring/真实HTTP socket + PostgreSQL16测试7项全绿：
PG更新为无小数及1～6位小数，真实列表和详情返回同一RFC3339字段，
分别解析后与PG/请求时刻一致。五位小数被保留，日志
`/private/tmp/csp-config-datetime-http.log`。没有用MockMvc或外层测试事务，
没有触及云数据库；全部写入独立Testcontainers数据库。

## 提交与真实红绿

- `7fec8f7`：identity测试，仅核验已有正确行为；原实现7项通过，
  不把它声称成后端缺陷红测。
- `0a99902`：schema工具测试先提交；云Python3.10.12实际3项执行，
  合法精度子用例和真实HTTP配置schema共22Failure、0Error。
  `/private/tmp/csp-config-datetime-python310-red.log`。
- `95a8733`：validation.py仅6新增2删除。严格正则仍检查完整RFC3339形状；
  日历/offset校验只解析整数秒，避免原生对小数位数的限制。
  小数必须至少一位数字，不能改变日历或offset是否有效。
  原响应不改、不截断，不改enum/pattern或业务契约。
- 文档提交：本说明与最终验证结果。

原3项云测试全绿，包含合成HTTP返回五位小数、实际identity契约和runtime，
无修改红测预期。缺时区、空格、非法日期/时间/offset仍拒绝。
`/private/tmp/csp-config-datetime-python310-green.log`。
在云仓库外独立工具副本使用修复，再真实GET旧云同配置列表：
HTTP200、success_body、errors=[]、unsupported=[]。
这只确认校验器修复，不是a3668f3新业务已部署或全栈验收。

本机schema suite58项全绿，相对origin/main实际比较七份契约文件，
breaking=[]、unsupported=[]：
`/private/tmp/csp-config-datetime-suite.log`。
identity模块完整Maven verify/打包/failsafe：
241项、0Failure/0Error/0Skipped、BUILD SUCCESS，耗时2分43秒；
`/private/tmp/csp-config-datetime-identity-full.log`。
提交规范C-01/02/03/04/08/09六项通过；
`/private/tmp/csp-config-datetime-commits.log`。最终文档提交正常hooks。
它仍是仓库已有JSON Schema子集，不证明完整JSON Schema或所有RFC3339边界，
既有闰秒及大小写分隔符支持边界没有在本次扩展。

## M3 分页只读结论

旧云GET tickets?page=-1返回200；当前M3源码也以Math.max(page,0)钳制，
size同样钳制1～100。冻结契约page minimum0、size minimum1 maximum100，
并声明参数校验失败400，没有描述非法分页钳制。
因此诊断计划的400与契约约束一致；不能将响应200当参数拒绝验收通过。
本分支未修改M3；由M3 owner判断并用独立红测治理，不跨服务修旧部署。

## 复验与部署边界

```sh
PATH=/opt/homebrew/opt/openjdk@17/bin:/opt/homebrew/bin:$PATH \
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
TMPDIR=/private/tmp DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock \
make it PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  MVN='./mvnw -pl services/d-identity -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'

TMPDIR=/private/tmp make -f scripts/contracts/gate.mk contract-schema-suite \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python CONTRACT_SCHEMA_BASE=origin/main
```

云red/green测试在runner私有700目录执行现有Python3.10，文件600；
没有升级Python、安装依赖、修改已部署源码或服务、打印JWT或响应body。
真实旧云读取持有既有部署共享锁，锁忙则退出；没有停止watch。
初始化room1=60仍未发送，留给主确认新部署后执行。
本变更无需服务部署即可更新独立验收工具；候选运行SHA门禁不能绕过。
