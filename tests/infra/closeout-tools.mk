.PHONY: test-closeout-make
test-closeout-make:
	@$(PYTHON) -B tests/infra/test_closeout_make.py -v

.PHONY: test-web-dns
test-web-dns: ## REQ-P-014 真实Docker重建后网关DNS回归（使用已有前端镜像）
	@$(PYTHON) -B tests/infra/test_web_dns.py -v
