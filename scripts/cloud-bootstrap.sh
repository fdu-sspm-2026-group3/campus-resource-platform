#!/usr/bin/env bash
# Install packages only. Registering a privileged deployment runner is a separate operation.
set -euo pipefail
umask 077

case "${CLOUD_APT_SOURCE:-official}" in
  official) repository=https://download.docker.com/linux/ubuntu ;;
  huawei) repository=https://repo.huaweicloud.com/docker-ce/linux/ubuntu ;;
  *) echo UNTRUSTED_DOCKER_APT_SOURCE >&2; exit 1 ;;
esac

if [[ "$(uname -s)" != Linux || "$(uname -m)" != x86_64 ]]; then
  echo UBUNTU_2204_AMD64_REQUIRED >&2; exit 1
fi
# /etc/os-release is owned by the operating system, never supplied by the checkout.
source /etc/os-release
if [[ "$ID" != ubuntu || "$VERSION_ID" != 22.04 ]]; then
  echo UBUNTU_2204_AMD64_REQUIRED >&2; exit 1
fi
if (( $(getconf _NPROCESSORS_ONLN) < 4 )); then
  echo CLOUD_CPU_TOO_SMALL >&2; exit 1
fi
if (( $(awk '/MemTotal:/ {print $2}' /proc/meminfo) < 15728640 )); then
  echo CLOUD_MEMORY_TOO_SMALL >&2; exit 1
fi
read -r capacity available < <(df -Pk / | awk 'NR==2 {print $2,$4}')
# A nominal 200G disk can expose 197G; do not reject it by demanding nominal capacity.
if (( capacity < 199229440 || available < 31457280 )); then
  echo CLOUD_DISK_TOO_SMALL >&2; exit 1
fi

privilege=()
if (( EUID != 0 )); then privilege=(sudo); fi
workspace=$(mktemp -d)
trap 'rm -rf "$workspace"' EXIT

"${privilege[@]}" apt-get update -o APT::Update::Error-Mode=any
"${privilege[@]}" apt-get install -y --no-install-recommends \
  ca-certificates curl gnupg git make python3 jq util-linux
curl --fail --show-error --silent --proto '=https' --proto-redir '=https' \
  --connect-timeout 10 --max-time 90 --retry 2 --location \
  "$repository/gpg" -o "$workspace/docker.asc"
fingerprint=$(gpg --batch --show-keys --with-colons "$workspace/docker.asc" \
  | awk -F: '$1=="fpr" {print $10; exit}')
if [[ "$fingerprint" != 9DC858229FC7DD38854AE2D88D81803C0EBFCD88 ]]; then
  echo DOCKER_SIGNING_KEY_MISMATCH >&2; exit 1
fi
gpg --batch --yes --dearmor -o "$workspace/docker.gpg" "$workspace/docker.asc"
"${privilege[@]}" install -d -m 0755 /etc/apt/keyrings
"${privilege[@]}" install -m 0644 "$workspace/docker.gpg" /etc/apt/keyrings/csp-docker.gpg
printf 'deb [arch=amd64 signed-by=/etc/apt/keyrings/csp-docker.gpg] %s jammy stable\n' \
  "$repository" > "$workspace/csp-docker.list"
"${privilege[@]}" install -m 0644 "$workspace/csp-docker.list" /etc/apt/sources.list.d/csp-docker.list
"${privilege[@]}" apt-get update -o APT::Update::Error-Mode=any
"${privilege[@]}" apt-get install -y --no-install-recommends \
  docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
"${privilege[@]}" systemctl enable --now docker

compose_version=$("${privilege[@]}" docker compose version --short)
if ! dpkg --compare-versions "${compose_version#v}" ge 2.24.4; then
  echo COMPOSE_2244_REQUIRED >&2; exit 1
fi
cat > "$workspace/base.yml" <<'YAML'
services:
  probe:
    image: scratch
    build: .
    ports: ["18080:80"]
YAML
cat > "$workspace/override.yml" <<'YAML'
services:
  probe:
    build: !reset null
    ports: !override ["127.0.0.1:28080:80"]
YAML
"${privilege[@]}" docker compose -p csp-bootstrap-probe \
  -f "$workspace/base.yml" -f "$workspace/override.yml" config --format json \
  | python3 -c 'import json,sys; s=json.load(sys.stdin)["services"]["probe"]; assert "build" not in s and len(s["ports"])==1 and s["ports"][0]["host_ip"]=="127.0.0.1"'
docker_info=$("${privilege[@]}" docker info --format '{{.Architecture}}')
if [[ "$docker_info" != x86_64 ]]; then echo DOCKER_AMD64_REQUIRED >&2; exit 1; fi
# No daemon.json replacement, firewall change, image pull, runner registration or deployment.
echo "CLOUD_BOOTSTRAP_READY compose=$compose_version source=${CLOUD_APT_SOURCE:-official}"
