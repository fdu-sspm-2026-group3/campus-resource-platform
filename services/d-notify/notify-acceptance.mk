NOTIFY_ACCEPTANCE_PYTHON ?= $(if $(PYTHON),$(PYTHON),python3)
export NOTIFY_ACCEPTANCE_SETTINGS_FILE NOTIFY_ACCEPTANCE_STATE_FILE

.PHONY: test-notify-acceptance-tools notify-acceptance-run notify-acceptance-restore
test-notify-acceptance-tools:
	@$(NOTIFY_ACCEPTANCE_PYTHON) -B -m unittest discover -s services/d-notify/tools -p 'test_*.py' -v
notify-acceptance-run notify-acceptance-restore:
	@$(NOTIFY_ACCEPTANCE_PYTHON) -B services/d-notify/tools/notify_acceptance.py $(patsubst notify-acceptance-%,%,$@)
