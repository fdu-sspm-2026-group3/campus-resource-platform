#!/usr/bin/env bash
# Prepare only an explicitly named operator; no sudo grants or workload service starts.
set -euo pipefail
umask 077
fail() { echo "$1" >&2; exit 1; }
(( EUID == 0 )) || fail CLOUD_OPERATOR_ROOT_REQUIRED
[[ "$(uname -s)" == Linux ]] || fail UBUNTU_2204_REQUIRED
source /etc/os-release
[[ "$ID" == ubuntu && "$VERSION_ID" == 22.04 ]] || fail UBUNTU_2204_REQUIRED
operator="${CLOUD_OPERATOR_USER:-}"
[[ "$operator" =~ ^[a-z][a-z0-9-]{2,30}$ ]] || fail CLOUD_OPERATOR_USER_REQUIRED
case "$operator" in root|csp|nobody) fail CLOUD_OPERATOR_RESERVED_USER ;; esac
for tool in useradd usermod getent loginctl stat readlink; do
  command -v "$tool" >/dev/null || fail CLOUD_OPERATOR_TOOLS_REQUIRED
done
getent group docker >/dev/null || fail CLOUD_DOCKER_GROUP_REQUIRED
home_dir="/home/$operator"
[[ ! -L /home && "$(stat -c %u /home)" == 0 ]] || fail UNSAFE_OPERATOR_HOME
if getent passwd "$operator" >/dev/null; then
  IFS=: read -r name password uid gid gecos actual_home shell < <(getent passwd "$operator")
  [[ "$name" == "$operator" && "$actual_home" == "$home_dir" && "$shell" == /bin/bash ]] \
    || fail CLOUD_OPERATOR_ACCOUNT_MISMATCH
  (( uid >= 1000 && uid < 60000 && uid != 10001 )) || fail CLOUD_OPERATOR_RESERVED_USER
  [[ -d "$home_dir" && ! -L "$home_dir" && "$(readlink -f "$home_dir")" == "$home_dir" ]] \
    || fail UNSAFE_OPERATOR_HOME
  [[ "$(stat -c %u "$home_dir")" == "$uid" ]] || fail UNSAFE_OPERATOR_HOME
else
  [[ ! -e "$home_dir" && ! -L "$home_dir" ]] || fail UNSAFE_OPERATOR_HOME
  useradd --create-home --home-dir "$home_dir" --shell /bin/bash "$operator"
  uid="$(id -u "$operator")"
  (( uid >= 1000 && uid < 60000 && uid != 10001 )) || fail CLOUD_OPERATOR_RESERVED_USER
fi
chmod 0700 "$home_dir"
usermod --append --groups docker "$operator"
loginctl enable-linger "$operator"
echo "CLOUD_OPERATOR_READY user=$operator home_mode=0700 state_transferred=false services_started=false"
