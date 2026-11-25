.PHONY: test-approval-script e2e-approval e2e-approval-timeout check-approval-commits
test-approval-script:
	$(PYTHON) -m unittest discover -s tests/e2e -p 'test_approval*.py' -v

e2e-approval:
	$(PYTHON) tests/e2e/workflow_http.py approval "$(ENV)"

e2e-approval-timeout:
	$(PYTHON) tests/e2e/workflow_http.py approval-timeout "$(ENV)"

check-approval-commits:
	bash scripts/check-commits.sh 5ffc952
