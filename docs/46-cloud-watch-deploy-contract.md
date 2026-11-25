# 云test部署与watch更新契约（REQ-P-014）

显式CLOUD_WATCH_DEPLOY_FILE，runner拥有的state/test内600登记文件，project=csp-test，
精确登记m1-seat/m2-room/m3-ticket/d-space四份已存在的cloud-test watch配置。
配置/凭据/token/env均在同state/test，state_dir相同，旧apply_commit一致。
只处理相同用户安装的四个固定unit，核验FragmentPath和ExecStart引用对应配置；
不扫描home、不改任意配置、不注册或安装unit，不production。

独立watch-deploy.lock防两个hook并行；停止unit在取得deploy.lock之前，
确保watch正在持锁时可退出。部署仍使用原deploy.lock串行。
新栈八容器健康、六服务actuator同新SHA验证后，每配置atomic replace仅apply_commit，
其他配置字节语义保持，退出部署锁后逐个restart。停止/更新前后核验配置未被更改。
构建/验证失败保留旧commit，在原deploy.lock内确认旧栈健康同旧SHA且配置一致，
才恢复四watch；不满足则保持停止并输出稳定状态，不伪报已恢复。
进程被强杀/机器重启不保证自动恢复，操作者需核验栈后按现有Make安装/恢复。

未设置登记文件时保持现有手动方案；CI长期自动部署须显式接入该变量，不能声称
旧SHA watch自动更新已完成。TEST_CLOUD_WATCH_DEPLOY_FILE独立test snippet注入，
production不接。主CI6dd917e已报告1workflow+3adapter共4项，通过证据不计5项。

提交序列contract → test（真实Docker/systemctl协议、锁顺序、更新与失败恢复红）
→ feat（独立hook与runtime嵌套）→ docs；正常hooks单scope<=400行，不部署ECS。
