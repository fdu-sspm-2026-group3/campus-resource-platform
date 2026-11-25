#!/usr/bin/env bash
set -euo pipefail
if [[ -z "${IDENTITY_KEY_FILE:-}" ]]; then
  echo "KEY_FILE_REQUIRED" >&2
  exit 2
fi
if [[ ! -f "${IDENTITY_JAR}" ]]; then
  echo "BUILD_REQUIRED: make build-java" >&2
  exit 2
fi
exec java -Dloader.main=com.fudan.csp.didentity.infrastructure.SigningKeyCommand \
  -cp "${IDENTITY_JAR}" org.springframework.boot.loader.launch.PropertiesLauncher \
  "$1" "${IDENTITY_KEY_FILE}"
