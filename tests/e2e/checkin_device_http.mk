CHECKIN_HTTP_PYTHON ?= $(if $(PYTHON),$(PYTHON),python3)
CHECKIN_HTTP_BASE_REF ?= 45680bd73976d6078ad86fc60967744f017f9966
export CHECKIN_HTTP_SETTINGS_FILE CHECKIN_HTTP_STATE_FILE

.PHONY: test-checkin-http-tools check-checkin-http-commits
test-checkin-http-tools:
	@$(CHECKIN_HTTP_PYTHON) -B -m unittest discover -s tests/e2e -p 'test_checkin_http*.py' -v

check-checkin-http-commits:
	@bash scripts/check-commits.sh "$(CHECKIN_HTTP_BASE_REF)"

.PHONY: checkin-http-plan checkin-http-prepare checkin-http-checkin checkin-http-rotate checkin-http-revoke checkin-http-rollover checkin-http-cleanup
checkin-http-plan checkin-http-prepare checkin-http-checkin checkin-http-rotate checkin-http-revoke checkin-http-rollover checkin-http-cleanup:
	@$(CHECKIN_HTTP_PYTHON) -B tests/e2e/checkin_device_http.py $(patsubst checkin-http-%,%,$@)
