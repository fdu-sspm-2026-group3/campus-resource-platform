CONTRACT_SCHEMA_PYTHON ?= $(if $(PYTHON),$(PYTHON),python3)
CONTRACT_SCHEMA_BASE ?= origin/main
export CONTRACT_SCHEMA_RUNTIME_PLAN

.PHONY: test-contract-schema contract-schema-diff contract-schema-runtime contract-schema-suite
test-contract-schema:
	@$(CONTRACT_SCHEMA_PYTHON) -B -m unittest discover -s tests/contracts -p 'test_*.py' -v
contract-schema-diff:
	@$(CONTRACT_SCHEMA_PYTHON) -B scripts/contracts/check.py diff --base "$(CONTRACT_SCHEMA_BASE)"
contract-schema-runtime:
	@$(CONTRACT_SCHEMA_PYTHON) -B scripts/contracts/check.py runtime
contract-schema-suite: test-contract-schema contract-schema-diff

# The owner can include this file without editing the existing smoke runner.
check-contract: contract-schema-diff
ifneq ($(strip $(CONTRACT_SCHEMA_RUNTIME_PLAN)),)
ct: contract-schema-runtime
endif
