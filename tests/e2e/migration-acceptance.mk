# Append with -f; shared Makefile and shared Compose resources stay untouched.
MIGRATION_PYTHON ?= $(PYTHON)

.PHONY: test-migration-tools
test-migration-tools: ## REQ-P-020/022/023 验收工具回归（无需 Docker）
	@$(MIGRATION_PYTHON) -B tests/e2e/migration_http/test_acceptance.py -v
	@$(MIGRATION_PYTHON) -B tests/e2e/migration_http/test_scenarios.py -v
