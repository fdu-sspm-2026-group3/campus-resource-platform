.PHONY: test-web-resource-reservations build-web-resource-reservations
check: test-web-resource-reservations
test-web-resource-reservations:
	@node --test web/src/admin/operations/reservations.test.mjs
build-web-resource-reservations:
	@cd web && npm run type-check && npm run build
