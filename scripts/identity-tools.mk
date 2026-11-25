# P4 identity lifecycle commands: paths are exported, credentials are never shell arguments.
IDENTITY_JAR ?= services/d-identity/target/d-identity-0.1.0-SNAPSHOT.jar
export IDENTITY_JAR IDENTITY_KEY_FILE

.PHONY: identity-key-init identity-key-inspect
identity-key-init: ## 在仓库外受限文件中预置身份密钥（不覆盖已有文件）
	@bash scripts/identity-key.sh init

identity-key-inspect: ## 离线校验身份密钥并仅输出公开kid
	@bash scripts/identity-key.sh inspect

export IDENTITY_BASE_URL IDENTITY_ENV IDENTITY_ADMIN_FILE IDENTITY_CREDENTIALS_FILE
export IDENTITY_TOKEN_FILE IDENTITY_TOKEN_ENV_FILE IDENTITY_SERVICE IDENTITY_USERNAME IDENTITY_GRANTS
export IDENTITY_WATCH_CYCLES IDENTITY_APPLY COMPOSE_FILES
override IDENTITY_ENV = $(ENV)

.PHONY: test-identity-tools identity-service-issue identity-service-renew identity-service-revoke identity-service-watch
test-identity-tools: ## 验证服务凭据客户端的HTTP传输和秘密文件边界
	@$(PYTHON) -B -m unittest discover -s tests/infra -p 'test_identity_*.py' -v

identity-service-issue: ## 管理员发行服务账号，秘密参数来自受限文件
	@$(PYTHON) -B scripts/identity_credentials.py issue

identity-service-renew: ## 服务重新登录并原子更新受限令牌文件
	@$(PYTHON) -B scripts/identity_credentials.py renew

identity-service-revoke: ## 管理员撤销服务账号并清理本地活凭据
	@$(PYTHON) -B scripts/identity_credentials.py revoke

identity-service-watch: ## 前台按到期时间自动刷新服务凭据
	@$(PYTHON) -B scripts/identity_credentials.py watch

check: test-identity-tools

export IDENTITY_SELECTED_ENV = $(ENV)
export IDENTITY_COMPOSE_ENV_FILE = $(ENV_FILE)
export IDENTITY_COMPOSE_PROJECT = $(PROJECT)
export IDENTITY_COMPOSE_FILES = $(COMPOSE_FILES)
export IDENTITY_PROD_APPROVED = $(APPROVED)

.PHONY: identity-apply-token
identity-apply-token: ## 用受限令牌覆盖文件重建单个既有消费容器并等待健康
	@$(PYTHON) -B scripts/identity_apply_token.py

export IDENTITY_SOURCE_FILE
.PHONY: identity-service-import
identity-service-import: ## 校验并导入管理页下载的受限服务凭据
	@$(PYTHON) -B scripts/identity_credentials.py import

export IDENTITY_RECEIPT_KEY_FILE
.PHONY: identity-receipt-key-init identity-receipt-key-inspect
identity-receipt-key-init: ## 离线预置独立回执秘密，已有文件不覆盖
	@bash scripts/identity-receipt-key.sh init

identity-receipt-key-inspect: ## 离线校验回执秘密并仅输出公开指纹
	@bash scripts/identity-receipt-key.sh inspect
