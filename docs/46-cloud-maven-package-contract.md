# 实际 package 覆盖修订（REQ-P-014）

原 go-offline 会解析 package 不需要的插件依赖；真实禁网检查已有1155件缓存后
仍缺 Maven dependency 插件传递依赖，不能把该检查等同业务源码可构建性。
本修订依据用户持续授权：不再无限补齐非 package 插件。

服务 Dockerfile 保留完整POM与源码复制、受审基础镜像/secret、cache、native连接与
读取超时、phase时限，但删除独立 dependency:go-offline RUN。实际 package 必须成功，
非零或超时照常阻断镜像；不跳过编译、不接受旧JAR、不吞错误、不绕生产main/tag门禁。
六服务仍由同一完整源码构建阶段产生，运行SHA仍由现有部署校验。

新cache工具coverage改为完整固定候选Git源码的原maven-build.sh package。
归档绑定候选/POM；只从该Git对象提取root POM、services文件，排除target/秘密，
禁网、offline、同policy cache。package失败输出MAVEN_CACHE_COVERAGE_INCOMPLETE；
只有全部六服务真实package成功才报coverage ready。
不修改既有tag，不自动部署，不重启watch。

先新增红测试：Dockerfile不再依赖go-offline、coverage完整源码/package、
真实shell package错误透传。随后实现，真实BuildKit禁网编译验证后交付。
