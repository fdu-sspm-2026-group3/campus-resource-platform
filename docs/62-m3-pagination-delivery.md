# REQ-M3-010 分页契约对齐交付

2026-11-26。用户授权从主 `423b00037c7a8f73b922af4e2be95d25fa7830bd`
建立独立树 `/private/tmp/csp-m3-pagination`，
分支 `feature/REQ-M3-010-pagination-validation`。
范围仅M3查询实现、新真实测试及本文，不改UI/shared、契约、迁移、种子、
RBAC、Make/CI、其他服务。无依赖新增，不推送、不部署，不修改云数据库。

## 契约与行为

冻结的 `GET /api/m3/v1/tickets` 定义page整数minimum0、默认0；
size整数minimum1/maximum100、默认20，参数错误已有400 INVALID_ARGUMENT。
旧实现把负page钳制到0、size钳制到1～100，导致非法请求HTTP200。
page与size用int相乘还使最大合法page的offset溢出为负数。

本次服务层先校验page/size，越界返回现有InvalidArgumentException，
400错误体包含code/message/traceId及details.field=page或size。
不新增错误码或契约上限。offset用long相乘并传给PG OFFSET，
最大合法int page仍可返回空页及真实total，不因溢出查询其他数据。
参数非整数/超过int类型继续由既有异常handler返回400。

当前授权filter仍在Controller/服务层之前执行；拒绝的旧JWT即使附带非法
分页仍收到权限403，身份上游故障仍503，匿名仍401，不被参数错误替代。
可见范围、过滤参数在非管理员时忽略、排序及默认分页语义未变。
有当前管理授权但JWT无旧claim可看全量，撤权后旧管理claim不能扩大范围。

## 独立提交与真实红绿

- `819f97a`：164行测试先提交。真实Spring HTTP socket、RSA JWT/JWKS、
  外部authorize HTTP及Testcontainers PostgreSQL，无MockMvc、被测逻辑mock
  或外层测试事务。12项执行，7Failure、0Error、0Skipped：
  六种越界参数实际200；最大合法page offset溢出。
  `/private/tmp/csp-m3-pagination-red.log`。
- `eedbcc3`：生产两类12新增6删除，单scope小于400行；
  原12项不改转绿，加既有TicketQueryHttpTest与TicketPermissionHttpTest，
  合计24项0Failure/0Error/0Skipped，BUILD SUCCESS。
  `/private/tmp/csp-m3-pagination-green.log`。
- 最终文档提交：本说明与完整验证结果。

完整M3模块Maven verify/打包/failsafe：177项、0Failure/0Error/0Skipped、
BUILD SUCCESS，耗时1分55秒；`/private/tmp/csp-m3-pagination-full.log`。
schema工具suite55项全绿，实际相对origin/main比较七份契约文件，
breaking=[]、unsupported=[]；`/private/tmp/csp-m3-pagination-schema.log`。
本树固定423b000，未包含主后来合入的date-time工具三项，所以总数为55。
提交门禁C-01/02/03/04/08/09六项通过；
`/private/tmp/csp-m3-pagination-commits.log`。最终提交均使用正常hooks。

测试覆盖负page两端、size0/负数/101/int最大值、非整数与int溢出，
默认0/20、size1/100、正常多页、同时间id倒序、最后空页及保留total、
最大合法page；上报人/维修人/管理员各自范围、越权筛选不扩大可见范围、
当前管理授权/撤销、当前read拒绝、上游故障、匿名鉴权。
失败分页和GET不新增工单或状态日志。所有数据库写入只用于独立fixture。

## 复验命令

```sh
PATH=/opt/homebrew/opt/openjdk@17/bin:/opt/homebrew/bin:$PATH \
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
TMPDIR=/private/tmp DOCKER_HOST=unix:///Users/bytedance/.docker/run/docker.sock \
make it PYTHON=/private/tmp/csp-workflow-tools/bin/python \
  MVN='./mvnw -pl services/m3-ticket -DargLine=-Djava.io.tmpdir=/private/tmp -Djunit.jupiter.tempdir.basedir=/private/tmp'

TMPDIR=/private/tmp make -f scripts/contracts/gate.mk contract-schema-suite \
  PYTHON=/private/tmp/csp-workflow-tools/bin/python CONTRACT_SCHEMA_BASE=origin/main

PATH=/opt/homebrew/bin:$PATH TMPDIR=/private/tmp make check-commits
```

定向测试在MVN追加
`-Dtest=TicketPaginationHttpTest,TicketQueryHttpTest,TicketPermissionHttpTest`。
新测试按默认Maven发现，无需Make/CI接线；后端路由未增删。
契约没有本次diff，不能把字段门禁称为契约语义的完整证明。

## 合入与云限制

主可merge本分支HEAD保留test→fix→docs，或顺序cherry-pick三笔提交。
不改当前部署版本、cache构建或旧云；云仍由主确认完整部署SHA后验收。
实际云page=-1、size0/101应400 INVALID_ARGUMENT，正常分页200且当前可见范围
不变。401/403只为鉴权边界，不能计业务分页通过。
本模块验证不替代全栈make verify、候选云部署或整业务链准出。
