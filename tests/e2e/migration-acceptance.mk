# Append with -f; shared Makefile and shared Compose resources stay untouched.
MIGRATION_PYTHON ?= $(PYTHON)
MIGRATION_BASELINE ?= d9d7abd
MIGRATION_CANDIDATE ?= HEAD
MIGRATION_TMPDIR ?= $(if $(TMPDIR),$(TMPDIR),/tmp)
MIGRATION_JAR ?= $(CURDIR)/services/d-space/target/d-space-0.1.0-SNAPSHOT.jar
MIGRATION_REPORT ?= $(MIGRATION_TMPDIR)/csp-migration-evidence-$(shell date +%s)-$(shell git rev-parse --short HEAD)
MIGRATION_PG_IMAGE ?= postgres:16-alpine

.PHONY: test-migration-tools
test-migration-tools: ## REQ-P-020/022/023 验收工具回归（无需 Docker）
	@$(MIGRATION_PYTHON) -B tests/e2e/migration_http/test_acceptance.py -v
	@$(MIGRATION_PYTHON) -B tests/e2e/migration_http/test_scenarios.py -v

.PHONY: migration-acceptance
migration-acceptance: test-migration-tools ## REQ-P-020/022/023 六库真实Flyway与种子保护验收
	@$(MAKE) --no-print-directory -f Makefile build-java MVN="$(MVN) -pl services/d-space -am -DargLine=-Djava.io.tmpdir=$(MIGRATION_TMPDIR) -Djunit.jupiter.tempdir.basedir=$(MIGRATION_TMPDIR)"
	@$(MIGRATION_PYTHON) -B tests/e2e/migration_http/acceptance.py \
		--baseline "$(MIGRATION_BASELINE)" --candidate "$(MIGRATION_CANDIDATE)" \
		--jar "$(MIGRATION_JAR)" --output "$(MIGRATION_REPORT)" --image "$(MIGRATION_PG_IMAGE)"
