SEAT_PREPARE_PYTHON ?= $(if $(PYTHON),$(PYTHON),python3)
export SEAT_PREPARE_SOURCE SEAT_PREPARE_OUTPUT
.PHONY: test-seat-prepare-tools seat-cloud-prepare
test-seat-prepare-tools:
	@$(SEAT_PREPARE_PYTHON) -B -m unittest discover -s tests/e2e -p 'test_seat_cloud_prepare.py' -v
seat-cloud-prepare:
	@$(SEAT_PREPARE_PYTHON) -B tests/e2e/seat_cloud_prepare.py
