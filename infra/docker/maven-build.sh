#!/usr/bin/env bash
# One bounded native transport for dependencies and compilation; no arbitrary options.
set -euo pipefail
connect=${CSP_MAVEN_CONNECT_TIMEOUT_MS:-10000}
read_timeout=${CSP_MAVEN_READ_TIMEOUT_MS:-30000}
phase_timeout=${CSP_MAVEN_PHASE_TIMEOUT_SECONDS:-600}
for value in "$connect" "$read_timeout" "$phase_timeout"; do
  [[ "$value" =~ ^[1-9][0-9]{0,5}$ ]] || { echo INVALID_MAVEN_TIMEOUT >&2; exit 1; }
done
(( connect >= 1000 && connect <= 30000 && read_timeout >= 1000 && read_timeout <= 120000 &&
   phase_timeout >= 60 && phase_timeout <= 900 )) || { echo INVALID_MAVEN_TIMEOUT >&2; exit 1; }
case "${1:-}" in
  go-offline) goal=dependency:go-offline ;;
  package) goal=package ;;
  *) echo INVALID_MAVEN_PHASE >&2; exit 1 ;;
esac
settings=${CSP_MAVEN_SETTINGS_PATH:-/run/secrets/csp_maven_settings}
repository=${CSP_MAVEN_CACHE_PATH:-/root/.m2/repository}
options=(-B -ntp -DskipTests -Dmaven.resolver.transport=native
  "-Daether.connector.connectTimeout=$connect"
  "-Daether.connector.requestTimeout=$read_timeout"
  -Daether.connector.http.retryHandler.count=1
  "-Dmaven.repo.local=$repository")
if [[ -f "$settings" ]]; then options+=(-s "$settings"); fi
echo "CLOUD_MAVEN phase=$1 status=running"
timeout --signal=TERM --kill-after=5s "${phase_timeout}s" mvn "${options[@]}" "$goal"
echo "CLOUD_MAVEN phase=$1 status=completed"
