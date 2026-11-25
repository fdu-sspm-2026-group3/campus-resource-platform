CHECKIN_PYTHON ?= $(if $(PYTHON),$(PYTHON),python3)
export CHECKIN_ROOM_ID CHECKIN_BEARER_FILE CHECKIN_HASHES_FILE CHECKIN_STATE_FILE CHECKIN_OPERATION_ID

.PHONY: test-checkin-device checkin-device-issue checkin-device-rotate checkin-device-revoke
test-checkin-device: ## 离线设备工具的真实子进程与文件安全回归
	@$(CHECKIN_PYTHON) -B -m unittest discover -s tests/infra -p 'test_checkin_device*.py' -v

checkin-device-issue: ## 离线发行设备凭证和摘要配置（不部署）
	@$(CHECKIN_PYTHON) -B scripts/checkin-device.py issue

checkin-device-rotate: ## 显式换发设备凭证（同operation ID可重放）
	@$(CHECKIN_PYTHON) -B scripts/checkin-device.py rotate

checkin-device-revoke: ## 离线撤销指定教室摘要及本地凭证（不部署）
	@$(CHECKIN_PYTHON) -B scripts/checkin-device.py revoke
