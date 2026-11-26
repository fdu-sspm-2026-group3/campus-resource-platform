.PHONY: test-web-notify-templates
test-web-notify-templates:
	@node --test web/src/admin/notify/template-idempotency.test.mjs
