# Maven cache 大归档只读挂载修订（REQ-P-014）

真实导出1155件官方Central核验文件成功；BuildKit seed首次失败于
`secret csp_cache_bundle too big. max size 500KiB`。这不是OCI来源验证失败。
归档只有公开artifact与重建marker，不包含settings/auth，不需secret挂载。

seed保持归档SHA、候选POM与每件文件校验，校验后生成受限临时目录，并作为
独立只读additional build context。warm使用`type=bind,from=csp-cache-bundle,readonly`，
只复制已核repository到原source-policy cache，sharing=locked、network=none，
不COPY缓存进输出镜像层，不导出业务镜像。候选POM与原maven-build.sh仍用于
禁网coverage；coverage失败保留失败证据，不能报告完整go-offline通过。

本修订只涉及新归档工具与对应测试，不改现有服务Dockerfile、标签或部署入口。
先提交本修订与红测试，再修实现；不重新下载1155件、不重试Docker load，
本地直接使用原官方归档核验出的OCI layout；ECS seed由主代理协调。
