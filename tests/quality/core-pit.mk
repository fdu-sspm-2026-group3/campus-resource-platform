# Append with -f. No edits to shared Makefile, POM or business test configuration.
PIT_PYTHON ?= $(PYTHON)
PIT_STAGE ?= m3
PIT_EVIDENCE ?=
PIT_BUDGET_SECONDS ?= 900
export PIT_STAGE PIT_EVIDENCE PIT_BUDGET_SECONDS

.PHONY: test-core-pit-tools core-pit
test-core-pit-tools:
	@$(PIT_PYTHON) -B tests/quality/test_pit_report.py -v
core-pit: test-core-pit-tools
	@$(PIT_PYTHON) -B tests/quality/run_pit.py --mvn "$(MVN)"
