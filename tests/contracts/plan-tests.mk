CONTRACT_SCHEMA_PYTHON ?= $(if $(PYTHON),$(PYTHON),python3)
.PHONY: test-contract-schema-plan
test-contract-schema-plan:
	@$(CONTRACT_SCHEMA_PYTHON) -B -m unittest discover -s tests/contracts -p 'test_plan.py' -v
.PHONY: test-contract-schema-gate
test-contract-schema-gate:
	@$(CONTRACT_SCHEMA_PYTHON) -B -m unittest discover -s tests/contracts -p 'test_gate.py' -v
.PHONY: test-contract-smoke-versions
test-contract-smoke-versions:
	@$(CONTRACT_SCHEMA_PYTHON) -B -m unittest discover -s tests/contracts -p 'test_smoke_versions.py' -v
