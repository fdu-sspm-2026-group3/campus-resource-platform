# 云CI测试离线参数接线契约（REQ-P-014）

当前cloud-deploy-test wrapper显式execute("deploy","test")，configuration用该参数，
不会因Make默认ENVdev选择dev。但CI显式ENV=test以避免后续递归误用。
不修改主代理正在变更的.github/workflows/ci.yml；新增独立infra/ci test步骤片段，
主代理替换部署step，保留原job的quality gate、develop push、runner ready与concurrency。

新增cloud-deploy-test-ci入口仅实际GitHub Actions develop push，checkout HEAD须等于
GITHUB_SHA，脚本不注册runner、不写GitHub设置。TEST_CLOUD_OFFLINE_ENABLED=true
与TEST_CLOUD_OFFLINE_ENV_FILE必须配对；映射CLOUD_OFFLINE_TEST=yes和env路径。
false/空不接受带离线路径，不继承宿主残留CLOUD_OFFLINE_*。不允许直接注入contexts，
仍由现有receipt、原registry manifest、layout哈希和本地imageID校验推导。
服务器已有经审核的归档/receipt/layout才可开启；未配置时下载失败仍正常失败。

仅test snippet有离线变量，production不变。可选TEST_CLOUD_KEY_PROBE_IMAGE
映射固定本地身份imageID；日志使用TEST_CLOUD_BUILD_LOG_FILE私有路径。
环境/源证明/归档不视为已完成平台配置。序列contract → test红 → feat → docs，
所有Make入口，单scope<=400行；主代理自行接入snippet。
