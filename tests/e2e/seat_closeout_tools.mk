SEAT_E2E_PYTHON ?= $(if $(PYTHON),$(PYTHON),python3)
SEAT_E2E_BASE_REF ?= 7a47d9d1adb7b10c59ca228157e9310b9fef8b06
export SEAT_E2E_SETTINGS_FILE SEAT_E2E_STATE_FILE

.PHONY: test-seat-closeout-tools seat-closeout-plan seat-closeout-prepare seat-closeout-before seat-closeout-grace seat-closeout-expire seat-closeout-restore
test-seat-closeout-tools:
	@$(SEAT_E2E_PYTHON) -B -m unittest discover -s tests/e2e -p 'test_seat_closeout*.py' -v

.PHONY: check-seat-closeout-commits
check-seat-closeout-commits:
	@bash scripts/check-commits.sh "$(SEAT_E2E_BASE_REF)"

seat-closeout-plan seat-closeout-prepare seat-closeout-before seat-closeout-grace seat-closeout-expire seat-closeout-restore:
	@$(SEAT_E2E_PYTHON) -B tests/e2e/seat_closeout_http.py $(patsubst seat-closeout-%,%,$@)
