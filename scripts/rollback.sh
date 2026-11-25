#!/usr/bin/env bash
set -euo pipefail
export VERSION="${1:-${VERSION:-}}"
exec "${PYTHON:-python3}" -B "$(dirname "${BASH_SOURCE[0]}")/production.py" rollback
