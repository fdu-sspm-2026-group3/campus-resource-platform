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
