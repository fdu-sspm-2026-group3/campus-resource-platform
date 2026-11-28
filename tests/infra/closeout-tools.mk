.PHONY: test-closeout-make
test-closeout-make:
	@$(PYTHON) -B tests/infra/test_closeout_make.py -v

.PHONY: test-web-dns
test-web-dns: ## REQ-P-014 真实Docker重建后网关DNS回归（使用已有前端镜像）
	@$(PYTHON) -B tests/infra/test_web_dns.py -v

.PHONY: test-gateway-recovery test-web-gateway-errors
test-gateway-recovery: ## 真实Docker连接拒绝、读超时及恢复回归
	@$(PYTHON) -B tests/infra/test_gateway_recovery.py -v

test-web-gateway-errors: ## 客户端网关故障与业务错误消费回归
	@node --test tests/web/gateway-errors.test.mjs

check: test-web-gateway-errors
