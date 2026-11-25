# Candidate owner include; keep original Makefile and CI recipes untouched.
ifeq (,$(filter %schema-tools.mk,$(MAKEFILE_LIST)))
include scripts/contracts/schema-tools.mk
endif
ENV ?= dev
contract-schema-runtime contract-schema-acceptance: export CONTRACT_SCHEMA_REQUIRE_BODY_COVERAGE = 1
export CONTRACT_SCHEMA_PLAN_SOURCE CONTRACT_SCHEMA_PLAN_OUTPUT CONTRACT_SCHEMA_REPO_ROOT

.PHONY: contract-schema-plan contract-schema-acceptance contract-schema-ci
contract-schema-plan:
	@ENV="$(ENV)" $(CONTRACT_SCHEMA_PYTHON) -B scripts/contracts/plan.py
contract-schema-acceptance:
	@$(CONTRACT_SCHEMA_PYTHON) -B scripts/contracts/check.py runtime
contract-schema-ci: contract-schema-suite
