# 通过第二个 -f 加载，保持共享 POM 和业务测试配置不变。
PIT_PYTHON ?= $(PYTHON)
PIT_STAGE ?= m3
PIT_EVIDENCE ?=
PIT_BUDGET_SECONDS ?= 900
PIT_PREPARE_BUDGET_SECONDS ?= 600
PIT_THREADS ?= 1
export PIT_STAGE PIT_EVIDENCE PIT_BUDGET_SECONDS PIT_PREPARE_BUDGET_SECONDS PIT_THREADS

.PHONY: test-core-pit-tools core-pit
test-core-pit-tools:
	@$(PIT_PYTHON) -B tests/quality/test_pit_report.py -v
	@$(PIT_PYTHON) -B tests/quality/test_pit_runner.py -v
test-core-pit-workflow:
	@$(PIT_PYTHON) -B tests/quality/test_pit_workflow.py -v
test-core-pit-context:
	@$(PIT_PYTHON) -B tests/quality/test_pit_context.py
test-core-pit-classunit:
	@$(PIT_PYTHON) -B tests/quality/test_pit_classunit.py
core-pit: test-core-pit-tools
	@$(PIT_PYTHON) -B tests/quality/run_pit.py --mvn "$(MVN)"
