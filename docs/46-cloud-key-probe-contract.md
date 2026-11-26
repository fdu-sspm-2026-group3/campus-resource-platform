# 非root云密钥预检契约（REQ-P-014）

root的key_directories保持原直接文件校验。非root仅校验目录自身metadata：
仓库外独立环境路径、无符号链接、UID10001拥有的700目录，不stat/read目录内秘密。
Docker daemon将配置目录只读挂载到临时容器，用户10001:10001、无网络、
read-only rootfs、cap-drop ALL、no-new-privileges、资源限制。
只使用已有Linux/amd64 d-identity实际imageID，--pull never，禁止下载、写入或初始化。

默认从该环境健康d-identity容器选择imageID并验证其身份与两只读挂载来源。
可显式CLOUD_KEY_PROBE_IMAGE完整sha256 imageID，用于尚无运行容器的环境；
本机image inspect要求服务d-identity、用户csp/10001，来源信任由操作者预先核验。
运行镜像仍受原test/prod门禁，probe不构成CI/prod批准或来源证明。

容器检查目录与文件owner/mode、类型、链接与大小，再复用已有Java inspect命令
验证RSA私公钥配对与回执格式，只输出公开kid和回执SHA256指纹。
主进程严格解析输出，错误不打印stderr/命令输出，runner无法读取秘密字节。
不改变密钥700/600，不给runner增加文件读权限，不增加任何真实密钥文件。
构建临时冻结JSON仍在当前部署用户700 state目录以600创建，同inode部署锁保持。

序列：contract(infra) → test(ci)（非root不能读秘密却能预检、Docker协议红、
错误与路径门禁、state写入）→ fix(ci)（独立probe module与key_directories分支）
→ docs(docs)（真实Python310非root与Docker验证、主代理准确Make入口）。
所有提交单scope<=400行，正常hooks；不改Compose/业务allowed/TOKENS，不部署ECS。
