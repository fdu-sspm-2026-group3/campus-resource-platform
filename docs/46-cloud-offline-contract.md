# REQ-P-014 test 离线基础镜像契约

ECS Docker Hub 拉取已真实失败，主代理有可访问官方 registry 的本机。
用户授权实现 test 专用可信转运；实际 SSH 传输及 ECS 导入由主代理执行。
来源 reference 和 digest 参数化，不生成或猜测供应商可信 digest，不使用公共加速器。

最小方案：匿名 HTTPS registry API 下载已给定完整 digest 的单平台 manifest、
config 及所有压缩 layers，每个对象验证 SHA256 和长度。manifest 必须是 Linux/amd64，
不自动挑选 multiarch index。OCI Image Layout 保留原始 manifest bytes 和 descriptors。
归档包含 source reference，但该记录不能代替主代理对 digest 来源的审核。

导入必须 `ENV=test` 且显式 `CLOUD_OFFLINE_TEST=yes`；先校验归档 SHA256，
原始 manifest digest、config digest/架构、全部 layer digest，并核对解压层 diff ID。
再生成 Docker load 格式，仅按 config SHA256（Docker image ID）访问，不伪造 RepoDigests。
产生 0600 基础镜像覆盖文件，只允许 PG/Maven/JRE/Node/nginx；生产明确拒绝此文件。
SSH 使用既有 known_hosts，禁止关闭主机密钥检查，目标路径参数不含 shell 元字符。
不自动部署、不通过该路径传输应用候选或生成可信 CI 清单。

备选为 registry SSH tunnel，可保持 registry 证明，但 Docker daemon 和短期 token/
registry CDN 路由更复杂，且需要长期远端连接。先实现可重复校验的归档方式。

独立提交顺序：

1 contract(infra)：本文件。
2 test(ci)：manifest/config/layer 篡改、架构、归档、生产拒绝和 Docker 实际导入红回归；
   Make 导出/验证/传输/导入入口。
3 feat(ci)：registry 下载与 OCI 包装、离线校验、image ID 导入，各块不超过 400 行。
4 docs(docs)：真实本机 amd64 导出/导入与剩余 SSH/ECS 步骤。
