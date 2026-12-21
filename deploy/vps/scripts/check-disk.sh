#!/usr/bin/env sh
set -eu

warn_percent="${SMARTREC_DISK_WARN_PERCENT:-75}"
critical_percent="${SMARTREC_DISK_CRITICAL_PERCENT:-85}"
docker_root="$(docker info --format '{{.DockerRootDir}}')"
used_percent="$(df -P "$docker_root" | awk 'NR == 2 { gsub(/%/, "", $5); print $5 }')"

case "$used_percent" in
  ''|*[!0-9]*) echo "Could not read disk usage for Docker data root: $docker_root" >&2; exit 2 ;;
esac

if [ "$used_percent" -ge "$critical_percent" ]; then
  message="CRITICAL SmartRec Docker storage usage ${used_percent}% at ${docker_root}; expand storage and preserve volumes."
  echo "$message" >&2
  command -v logger >/dev/null 2>&1 && logger -p daemon.crit -t smartrec-disk "$message" || true
  exit 2
fi
if [ "$used_percent" -ge "$warn_percent" ]; then
  message="WARNING SmartRec Docker storage usage ${used_percent}% at ${docker_root}; plan capacity expansion."
  echo "$message" >&2
  command -v logger >/dev/null 2>&1 && logger -p daemon.warning -t smartrec-disk "$message" || true
  exit 1
fi

echo "OK SmartRec Docker storage usage ${used_percent}% at ${docker_root}."
