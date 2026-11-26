#!/usr/bin/env bash
# Read-only source validation; never installs packages or contacts a Docker registry.
set -euo pipefail
umask 077
case "${CLOUD_APT_SOURCE:-huawei}" in
  official) repository=https://download.docker.com/linux/ubuntu ;;
  huawei) repository=https://repo.huaweicloud.com/docker-ce/linux/ubuntu ;;
  huawei-mirrors) repository=https://mirrors.huaweicloud.com/docker-ce/linux/ubuntu ;;
  *) echo UNTRUSTED_DOCKER_APT_SOURCE >&2; exit 1 ;;
esac
workspace=$(mktemp -d)
trap 'rm -rf "$workspace"' EXIT
fetch() {
  curl --fail --show-error --silent --location --proto '=https' --proto-redir '=https' \
    --connect-timeout 10 --max-time 90 --retry 1 "$1" -o "$2"
}
fetch "$repository/gpg" "$workspace/docker.asc"
fingerprint=$(gpg --batch --show-keys --with-colons "$workspace/docker.asc" \
  | awk -F: '$1=="fpr" {print $10; exit}')
if [[ "$fingerprint" != 9DC858229FC7DD38854AE2D88D81803C0EBFCD88 ]]; then
  echo DOCKER_SIGNING_KEY_MISMATCH >&2; exit 1
fi
gpg --batch --dearmor -o "$workspace/docker.gpg" "$workspace/docker.asc"
fetch "$repository/dists/jammy/InRelease" "$workspace/InRelease"
gpgv --keyring "$workspace/docker.gpg" "$workspace/InRelease" \
  > "$workspace/verified" 2> "$workspace/signature"
fetch "$repository/dists/jammy/stable/binary-amd64/Packages.gz" "$workspace/Packages.gz"
read -r expected size < <(awk '
  /^SHA256:/ {sha=1;next}
  sha && $3=="stable/binary-amd64/Packages.gz" {print $1,$2;exit}
  sha && /^[^ ]/ {sha=0}
' "$workspace/InRelease")
actual=$(sha256sum "$workspace/Packages.gz" | awk '{print $1}')
if [[ "$actual" != "$expected" || "$(wc -c < "$workspace/Packages.gz" | tr -d ' ')" != "$size" ]]; then
  echo DOCKER_PACKAGE_INDEX_HASH_MISMATCH >&2; exit 1
fi
gzip -dc "$workspace/Packages.gz" > "$workspace/Packages"
for package in docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin; do
  if ! grep -qx "Package: $package" "$workspace/Packages"; then
    echo DOCKER_REQUIRED_PACKAGE_MISSING >&2; exit 1
  fi
done
echo "DOCKER_SIGNED_SOURCE_READY fingerprint=$fingerprint packages=5 architecture=amd64 suite=jammy"
