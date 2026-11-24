# P4 identity lifecycle commands: paths are exported, credentials are never shell arguments.
IDENTITY_JAR ?= services/d-identity/target/d-identity-0.1.0-SNAPSHOT.jar
export IDENTITY_JAR IDENTITY_KEY_FILE

.PHONY: identity-key-init identity-key-inspect
identity-key-init: ## 在仓库外受限文件中预置身份密钥（不覆盖已有文件）
	@bash scripts/identity-key.sh init

identity-key-inspect: ## 离线校验身份密钥并仅输出公开kid
	@bash scripts/identity-key.sh inspect
