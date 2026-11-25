# Append with -f. No edits to shared Makefile, POM or business test configuration.
PIT_PYTHON ?= $(PYTHON)
PIT_STAGE ?= m3
PIT_EVIDENCE ?=
PIT_BUDGET_SECONDS ?= 900
PIT_THREADS ?= 1
export PIT_STAGE PIT_EVIDENCE PIT_BUDGET_SECONDS PIT_THREADS

.PHONY: test-core-pit-tools core-pit
test-core-pit-tools:
	@$(PIT_PYTHON) -B tests/quality/test_pit_report.py -v
test-core-pit-context:
	@$(PIT_PYTHON) -B tests/quality/test_pit_context.py
test-core-pit-classunit:
	@$(PIT_PYTHON) -B tests/quality/test_pit_classunit.py
core-pit: test-core-pit-tools
	@$(PIT_PYTHON) -B tests/quality/run_pit.py --mvn "$(MVN)"
