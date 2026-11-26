include web/src/admin/operations/reservations-tools.mk
test-web-seat-operations: test-web-resource-reservations
.PHONY: test-web-seat-operations test-web-seat-violations test-web-checkin-screen check-web-seat-closeout
test-web-seat-operations:
	@node --test web/src/admin/operations/operations.test.mjs
test-web-seat-violations:
	@node --test web/src/student/violations/violations.test.mjs
test-web-checkin-screen:
	@node --test web/src/device/checkin-screen.test.mjs
check-web-seat-closeout: test-web-seat-operations test-web-seat-violations test-web-checkin-screen
	@cd web && npm run type-check
	@cd web && npm run build
