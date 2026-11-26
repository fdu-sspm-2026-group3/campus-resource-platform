.PHONY: test-closeout-make
test-closeout-make:
	@$(PYTHON) -B tests/infra/test_closeout_make.py -v
