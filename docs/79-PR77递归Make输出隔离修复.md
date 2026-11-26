# PR77 递归 Make 输出隔离修复

TASK-P-013-CI-MAKE，关联REQ-P-013、REQ-P-014。
用户授权修复PR77的CI报错并正常推送对应feature；
基线d32a3d2，main26191e5。范围仅云就绪检查测试夹具与过程文档，
不改业务源码、契约、权限、真实GitHub配置或运行部署。

## 诊断与方案

实际GitHub运行45814716088，静态作业139900822599的
“云端编排与服务器工具回归”失败：
test_req_p_013_make_without_auth_and_private_token_file_never_echo_secret
在infra/tests/test_cloud_repo_readiness.py:186解析stdout时JSONDecodeError。
八项测试中七项通过，一项Error；质量门禁因静态失败而判红，
构建、契约和提交检查已通过。原失败不改写。

本机通过Make及MAKEFLAGS=w/MFLAGS=-w复现相同JSONDecodeError，
日志/private/tmp/csp-pr77-ci-readiness-original-red.log。
GNU Make递归目录提示进入stdout，夹具把提示和工具JSON一起解析；
原无凭据工具仍应返回GITHUB_AUTH_REQUIRED、repoReady=false及非零退出。

采用最小夹具修复：子Make显式--no-print-directory并清除父Make控制变量，
使用Makefile已有cloud-tools接线；工具JSON保持严格完整解析。
备选从stdout截取JSON会掩盖其他输出污染，因此不采用。
不放宽质量门禁、鉴权拒绝、token文件权限或个人信息保护。

## 提交与验证计划

1 test(infra)：真实父Make显式打印目录，运行完整就绪测试并复现原夹具失败。
2 fix(infra)：隔离子Make控制环境和目录输出，保留真实工具调用与认证断言。
3 docs(docs)：记录新增红绿、完整云工具/静态门禁及实际远程状态。

测试和修复独立提交，正常hooks，不使用force或--no-verify。
适用验证为真实Make/socket/file工具回归和分支提交检查；
既有业务Java/云验收不因夹具修改重复计数或更换ECS运行版本。

## 已交修复与实际验证

- 9bd35bc先新增真实父Make回归。父入口显式--print-directory和ENV=test，
  子suite核验实际w标志及test环境，随后原JSON测试仍Error；外层九项有一项Failure。
  日志/private/tmp/csp-pr77-ci-readiness-new-red.log，未把准备失败算红测。
- 04852ac仅修infra/tests/test_cloud_repo_readiness.py：清除子进程的
  MAKEFLAGS/MFLAGS/MAKELEVEL/MAKEOVERRIDES，显式--no-print-directory，
  使用Makefile已经include的cloud目标。继续完整json.loads(stdout)，
  无凭据非零及GITHUB_AUTH_REQUIRED、私有token权限断言保持。
- 同时开启父MAKEFLAGS=w/MFLAGS=-w、重复-f的CI入口及ENV=test，
  原八项和新增一项共九项全部通过，10.268秒；
  日志/private/tmp/csp-pr77-ci-readiness-green.log。
- CI原命令make -f Makefile -f scripts/cloud-tools.mk test-cloud退出0，
  22组汇总102项工具测试通过；日志/private/tmp/csp-pr77-ci-cloud-green.log。
- 静态作业后续既有Make工具、跨库/伪测试/追踪矩阵、部署版本和E2E入口
  回归退出0，15组汇总118项通过；日志/private/tmp/csp-pr77-ci-static-rest-green.log。
  这些是工具/静态验证，不计作新的业务Java或真实云业务测试。

初始CI失败保留。提交与推送继续采用对应feature正常历史；新远程CI尚需
读取实际结果，不以本机绿测代填GitHub质量门禁状态。业务源码和ECS版本未改。
