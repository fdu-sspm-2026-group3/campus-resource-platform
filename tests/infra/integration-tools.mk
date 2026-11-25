.PHONY: test-integration-gate
test-integration-gate:
	@$(PYTHON) -B tests/infra/test_integration_gate.py -v
