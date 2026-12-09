# Standalone until the integrating agent includes this file from Makefile.
CLOUD_STATE_DIR ?= /var/lib/csp
CLOUD_RUNNER_DIR ?= /opt/csp-runner
export CLOUD CLOUD_STATE_DIR CLOUD_ENV_FILE CLOUD_TOKEN_ENV_FILE CLOUD_RUNNER_DIR
export CLOUD_PROBE_IMAGE CLOUD_TRUSTED_REGISTRIES
export CLOUD_BUILD_LOG_FILE
ifneq ($(strip $(CLOUD_MAVEN_MIRROR_URL)$(CLOUD_MAVEN_TRUSTED_URLS)$(CLOUD_MAVEN_SETTINGS_FILE)$(CLOUD_MAVEN_CONNECT_TIMEOUT_MS)$(CLOUD_MAVEN_READ_TIMEOUT_MS)$(CLOUD_MAVEN_PHASE_TIMEOUT_SECONDS)),)
export CLOUD_MAVEN_MIRROR_URL CLOUD_MAVEN_TRUSTED_URLS CLOUD_MAVEN_SETTINGS_FILE
export CLOUD_MAVEN_CONNECT_TIMEOUT_MS CLOUD_MAVEN_READ_TIMEOUT_MS CLOUD_MAVEN_PHASE_TIMEOUT_SECONDS
endif
export TEST_CLOUD_MAVEN_MIRROR_URL TEST_CLOUD_MAVEN_TRUSTED_URLS TEST_CLOUD_MAVEN_SETTINGS_FILE
export TEST_CLOUD_MAVEN_CONNECT_TIMEOUT_MS TEST_CLOUD_MAVEN_READ_TIMEOUT_MS TEST_CLOUD_MAVEN_PHASE_TIMEOUT_SECONDS
.PHONY: cloud-maven-prepare test-cloud-maven
cloud-maven-prepare: ## test专用生成受审精确mirror的私有BuildKit settings，不探测不部署
	@$(PYTHON) -B scripts/cloud_maven.py prepare
test-cloud: test-cloud-maven
test-cloud-maven:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_maven.py' -v
.PHONY: test-cloud-maven-transport
test-cloud-maven-transport: ## 实际Maven3.9连接本地无响应HTTP服务验证native读取超时
	@CLOUD_MAVEN_TEST_HOME="$(CLOUD_MAVEN_TEST_HOME)" CLOUD_MAVEN_TEST_IMAGE="$(CLOUD_MAVEN_TEST_IMAGE)" \
	  $(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_maven_transport.py' -v
export CLOUD_APPLY_COMMIT
export CLOUD_SNAPSHOT_PROBE_IMAGE
export CLOUD_KEY_PROBE_IMAGE
export CLOUD_KEY_DOCKER_PROBE_IMAGE
export CLOUD_OPERATOR_USER CLOUD_STATE_TRANSFER_USER
export CLOUD_WATCH_DEPLOY_FILE TEST_CLOUD_WATCH_DEPLOY_FILE
export TEST_CLOUD_OFFLINE_ENABLED TEST_CLOUD_OFFLINE_ENV_FILE TEST_CLOUD_KEY_PROBE_IMAGE TEST_CLOUD_BUILD_LOG_FILE
export CLOUD_OFFLINE_TEST CLOUD_OFFLINE_ARCHIVE CLOUD_OFFLINE_SHA256 CLOUD_OFFLINE_ENV_FILE
export CLOUD_OFFLINE_IMAGE_KEY CLOUD_OFFLINE_SSH_TARGET CLOUD_OFFLINE_REMOTE_ARCHIVE CLOUD_REGISTRY_AUTH_HOST
export ENV
export CLOUD_APT_SOURCE CLOUD_RUNNER_VERSION CLOUD_RUNNER_SHA256 CLOUD_RUNNER_TOKEN_FILE
export CLOUD_RUNNER_NAME CLOUD_RUNNER_URL CLOUD_RUNNER_USER
export CLOUD_RUNNER_ARCHIVE
export CLOUD_REPO_TOKEN_FILE
.PHONY: cloud-repo-readiness test-cloud-repo-readiness
cloud-repo-readiness: ## 仅GET核验GitHub保护审批runner与变量，输出无秘密JSON
	@$(PYTHON) -B scripts/cloud-repo-readiness.py
test-cloud-repo-readiness:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_repo_readiness.py' -v
test-cloud: test-cloud-repo-readiness
export CLOUD_CACHE_REPOSITORY CLOUD_CACHE_ARCHIVE CLOUD_CACHE_SHA256 CLOUD_CACHE_CANDIDATE
export CLOUD_CACHE_OFFLINE_ENV_FILE CLOUD_CACHE_TRUSTED_REGISTRIES CLOUD_CACHE_BUILD_LOG_FILE
.PHONY: cloud-maven-cache-export cloud-maven-cache-verify cloud-maven-cache-seed test-cloud-maven-cache
cloud-maven-cache-export:
	@$(PYTHON) -B scripts/cloud-maven-cache.py export
cloud-maven-cache-verify:
	@$(PYTHON) -B scripts/cloud-maven-cache.py verify
cloud-maven-cache-seed:
	@$(PYTHON) -B scripts/cloud-maven-cache.py seed
test-cloud-maven-cache:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_maven_cache.py' -v
test-cloud: test-cloud-maven-cache
.PHONY: cloud-runner-import test-cloud-runner-archive
cloud-runner-import: ## 精确官方归档SHA与ELF核验后仅解包到空私有目录，不网络不注册
	@$(PYTHON) -B scripts/cloud-runner.py import
test-cloud-runner-archive:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_runner_archive.py' -v
test-cloud: test-cloud-runner-archive
export IDENTITY_KEY_DIRECTORY IDENTITY_RECEIPT_KEY_DIRECTORY
export IDENTITY_WATCH_CONFIG_FILE IDENTITY_WATCH_UNIT_DIR IDENTITY_WATCH_UNIT_FILE IDENTITY_WATCH_PYTHON

.PHONY: test-cloud test-cloud-compose test-cloud-bootstrap test-cloud-runtime test-cloud-workflow
test-cloud: test-cloud-compose test-cloud-bootstrap test-cloud-runtime test-cloud-workflow test-cloud-production test-cloud-images
.PHONY: test-cloud-offline
test-cloud: test-cloud-offline
.PHONY: test-cloud-python-compat
test-cloud: test-cloud-python-compat
.PHONY: test-cloud-log
test-cloud: test-cloud-log
.PHONY: test-cloud-safe-apply cloud-identity-apply
.PHONY: test-cloud-key-probe
.PHONY: test-cloud-watch-deploy
test-cloud: test-cloud-watch-deploy
test-cloud-watch-deploy:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_watch_deploy.py' -v
.PHONY: cloud-deploy-test-ci test-cloud-ci-offline
cloud-deploy-test-ci: ## GitHub develop push专用显式test与受审离线变量映射
	@$(PYTHON) -B scripts/cloud-ci-test.py
test-cloud: test-cloud-ci-offline
test-cloud-ci-offline:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_ci_offline.py' -v
.PHONY: cloud-operator-prepare cloud-state-transfer test-cloud-operator test-cloud-operator-linux
cloud-operator-prepare: ## 显式root准备非root账号home docker组与linger，不迁state不启动服务
	@bash scripts/cloud-operator-prepare.sh
cloud-state-transfer: ## 显式root对空闲既有锁同inode移交state与锁owner，不递归
	@$(PYTHON) -B scripts/cloud-state-transfer.py
test-cloud: test-cloud-operator
test-cloud-operator:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_operator.py' -v
test-cloud-operator-linux:
	@$(PYTHON) -B infra/tests/cloud_operator_linux.py -v
test-cloud: test-cloud-key-probe
test-cloud-key-probe:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_key_probe.py' -v
.PHONY: test-cloud-key-nonroot-linux
test-cloud-key-nonroot-linux:
	@$(PYTHON) -B infra/tests/cloud_key_nonroot_linux.py -v
.PHONY: test-cloud-key-docker
test-cloud-key-docker: ## 已有本地身份镜像的独立UID10001只读Java密钥预检
	@test -n "$(CLOUD_KEY_DOCKER_PROBE_IMAGE)" || (echo CLOUD_KEY_DOCKER_PROBE_IMAGE_REQUIRED >&2; exit 1)
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_key_docker.py' -v
.PHONY: test-cloud-snapshot-docker
test-cloud-snapshot-docker: ## 已有本地镜像的独立真实容器重建验证，不拉取
	@test -n "$(CLOUD_SNAPSHOT_PROBE_IMAGE)" || (echo CLOUD_SNAPSHOT_PROBE_IMAGE_REQUIRED >&2; exit 1)
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_snapshot_docker.py' -v
test-cloud: test-cloud-safe-apply
.PHONY: test-cloud-watch-apply
test-cloud: test-cloud-watch-apply
test-cloud-watch-apply:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_watch_apply.py' -v
test-cloud-safe-apply:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_safe_apply.py' -v
cloud-identity-apply: ## test专用共享部署锁，同运行提交镜像刷新单服务凭据
	@$(PYTHON) -B scripts/cloud-identity-apply.py
test-cloud-log:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_log.py' -v
.PHONY: test-cloud-identity-slots
test-cloud: test-cloud-identity-slots
.PHONY: test-cloud-identity-watch cloud-identity-watch-prepare cloud-identity-watch-install
test-cloud: test-cloud-identity-watch
test-cloud-identity-watch:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_identity_watch.py' -v
cloud-identity-watch-prepare: ## 仅生成可审阅非root用户systemd单元，不安装启动
	@$(PYTHON) -B scripts/cloud-identity-watch.py prepare --config "$(IDENTITY_WATCH_CONFIG_FILE)"
cloud-identity-watch-install: ## 显式安装启动已经核验的用户watch单元
	@$(PYTHON) -B scripts/cloud-identity-watch.py install --config "$(IDENTITY_WATCH_CONFIG_FILE)"
test-cloud-identity-slots: ## 实际HTTP续期撤销及apply的全部已确认凭据用途
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_identity_slots.py' -v
test-cloud-python-compat: ## 云端Python3.10语法、模块加载及流式哈希回归
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_python_compat.py' -v
test-cloud-offline:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_offline.py' -v
.PHONY: cloud-offline-export cloud-offline-verify cloud-offline-send cloud-offline-import
cloud-offline-export: ## test专用：按可信digest下载原始registry对象并生成OCI归档
	@$(PYTHON) -B scripts/cloud-offline.py export
cloud-offline-verify: ## test专用：核对OCI归档SHA256、manifest/config/layer/diffID
	@$(PYTHON) -B scripts/cloud-offline.py verify
cloud-offline-send: ## test专用：known_hosts校验下通过SSH传输已核验OCI归档
	@$(PYTHON) -B scripts/cloud-offline.py send
cloud-offline-import: ## test专用：核验并导入OCI，只产生imageID覆盖，不伪造RepoDigests
	@$(PYTHON) -B scripts/cloud-offline.py import
.PHONY: test-cloud-images
test-cloud-images:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_images.py' -v
.PHONY: cloud-image-probe
cloud-image-probe: ## 仅拉取显式可信registry的完整digest并检查Linux/amd64
	@$(PYTHON) -B scripts/cloud-images.py
.PHONY: test-cloud-production
test-cloud-production:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_production.py' -v
.PHONY: test-cloud-release-context
test-cloud: test-cloud-release-context
test-cloud-release-context: ## 验证生产发布上下文与限定GitHub的进程认证接线
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_release_context.py' -v
test-cloud-compose:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_compose.py' -v

.PHONY: test-cloud-m3-endpoint
test-cloud-m3-endpoint:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_m3_endpoint.py' -v
test-cloud: test-cloud-m3-endpoint
test-cloud-bootstrap:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_bootstrap.py' -v
test-cloud-runtime:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_runtime.py' -v
test-cloud-workflow:
	@$(PYTHON) -B -m unittest discover -s infra/tests -p 'test_cloud_workflow.py' -v

.PHONY: cloud-bootstrap cloud-doctor cloud-deploy-test cloud-deploy-prod cloud-rollback
.PHONY: cloud-source-probe
cloud-source-probe: ## 只读验证Docker源公钥、InRelease签名和amd64索引SHA256
	@bash scripts/cloud-source-probe.sh
.PHONY: cloud-source-probe-container
cloud-source-probe-container: ## 使用已有本地含gpg镜像只读验证签名源（不拉镜像）
	@test -n "$(CLOUD_PROBE_IMAGE)" || (echo CLOUD_PROBE_IMAGE_REQUIRED >&2; exit 1)
	@docker run --rm --pull=never --user 0 --entrypoint /bin/bash \
	  -e CLOUD_APT_SOURCE="$(CLOUD_APT_SOURCE)" -v "$(CURDIR):/workspace:ro" \
	  -w /workspace "$(CLOUD_PROBE_IMAGE)" scripts/cloud-source-probe.sh
cloud-bootstrap: ## Ubuntu22.04 amd64 安装签名 Docker 包及工具，不注册 runner
	@bash scripts/cloud-bootstrap.sh
cloud-doctor: ## 只读验证云主机、Docker、配置、秘密文件及可信来源
	@$(PYTHON) -B scripts/cloud-runtime.py doctor "$(ENV)"
cloud-deploy-test: ## 加锁构建与部署云test并检查运行提交
	@$(PYTHON) -B scripts/cloud-runtime.py deploy test
cloud-deploy-prod: ## 加锁复用人工审批与main标签digest生产门禁
	@$(PYTHON) -B scripts/cloud-runtime.py deploy prod
cloud-rollback: ## 加锁复用生产回滚门禁，保留数据库
	@$(PYTHON) -B scripts/cloud-runtime.py rollback prod

.PHONY: cloud-runner-download cloud-runner-register cloud-runner-service
.PHONY: cloud-runner-probe
cloud-runner-probe: ## 仅官方下载校验并解包预检，可在非Linux宿主准备，不注册
	@$(PYTHON) -B scripts/cloud-runner.py probe
cloud-runner-download: ## 下载指定版本runner并核对独立SHA256
	@$(PYTHON) -B scripts/cloud-runner.py download
cloud-runner-register: ## 显式注册csp-cloud runner，令牌来自受限文件
	@$(PYTHON) -B scripts/cloud-runner.py register
cloud-runner-service: ## 显式安装启动runner systemd服务
	@$(PYTHON) -B scripts/cloud-runner.py service
