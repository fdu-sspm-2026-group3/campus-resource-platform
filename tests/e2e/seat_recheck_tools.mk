SEAT_RECHECK_PYTHON ?= $(if $(PYTHON),$(PYTHON),python3)
export M1_RECHECK_RUNTIME_SHA M1_RECHECK_RUNTIME_ROOT M1_RECHECK_TOOL_SHA
export M1_RECHECK_MANIFEST M1_RECHECK_ORIGINAL M1_RECHECK_REPORT
.PHONY: test-seat-recheck-tools seat-recheck-expiry seat-recheck-completion
test-seat-recheck-tools:
	@$(SEAT_RECHECK_PYTHON) -B -m unittest discover -s tests/e2e -p 'test_seat_closeout_recheck.py' -v
seat-recheck-expiry seat-recheck-completion:
	@$(SEAT_RECHECK_PYTHON) -B tests/e2e/seat_closeout_recheck.py $(patsubst seat-recheck-%,%,$@)
