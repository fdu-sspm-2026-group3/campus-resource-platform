ifeq (,$(filter web/src/admin/operations/reservations-tools.mk,$(MAKEFILE_LIST)))
include web/src/admin/operations/reservations-tools.mk
endif
RESOURCE_SCHEDULE_MVN ?= ./mvnw
.PHONY: test-resource-reservation-api check-resource-reservations
test-resource-reservation-api:
	@$(MAKE) --no-print-directory test MVN="$(RESOURCE_SCHEDULE_MVN) -pl services/m1-seat -am -Dtest=ResourceReservationScheduleHttpTest -Dsurefire.failIfNoSpecifiedTests=false"
check-resource-reservations: test-resource-reservation-api test-web-resource-reservations test-web-navigation-closeout
