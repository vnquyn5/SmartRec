#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/../.." && pwd)"
cd "$REPO_ROOT"

ENV_FILE="deploy/gpu/.env.gpu"
ENV_EXAMPLE="deploy/gpu/.env.gpu.example"
SKIP_ENV=false
NO_BUILD=false

usage() {
  cat <<'EOF'
Usage: ./deploy/gpu/setup.sh [--skip-env] [--no-build]
  --skip-env  Skip host Docker/NVIDIA toolkit installation; still verify GPU.
  --no-build  Start/recreate the Compose stack without building images.
EOF
}

while (($#)); do
  case "$1" in
    --skip-env) SKIP_ENV=true ;;
    --no-build) NO_BUILD=true ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

if [[ ! -f "$ENV_FILE" ]]; then
  cp "$ENV_EXAMPLE" "$ENV_FILE"
  chmod 600 "$ENV_FILE"
  echo "Created $ENV_FILE from the example."
fi

# Load environment values from the local deployment file. Treat that file as
# trusted shell-style configuration and never print its contents.
set -a
# shellcheck disable=SC1091
source "$ENV_FILE"
set +a

set_env_value() {
  local key="$1" value="$2"
  SETUP_ENV_KEY="$key" SETUP_ENV_VALUE="$value" SETUP_ENV_FILE="$ENV_FILE" \
    python3 - <<'PY'
import os
from pathlib import Path

path = Path(os.environ["SETUP_ENV_FILE"])
key = os.environ["SETUP_ENV_KEY"]
value = os.environ["SETUP_ENV_VALUE"]
lines = path.read_text().splitlines()
replacement = f"{key}={value}"
found = False
for i, line in enumerate(lines):
    if line.startswith(f"{key}="):
        lines[i] = replacement
        found = True
if not found:
    lines.append(replacement)
path.write_text("\n".join(lines) + "\n")
path.chmod(0o600)
PY
  export "$key=$value"
}

prompt_secret_if_missing() {
  local key="$1" required="$2" current="${!1:-}"
  if [[ -z "$current" || "$current" == replace-* ]]; then
    if [[ -r /dev/tty ]]; then
      if [[ "$required" == true ]]; then
        read -r -s -p "$key is required; enter value: " current </dev/tty
        printf '\n' >/dev/tty
      else
        read -r -s -p "$key (optional; Enter to leave blank): " current </dev/tty
        printf '\n' >/dev/tty
      fi
    fi
    if [[ -z "$current" ]]; then
      if [[ "$required" == true ]]; then
        echo "Missing required $key. Set it in $ENV_FILE and rerun." >&2
        return 1
      fi
      echo "Reminder: $key is blank; Gemini fallback will remain unavailable." >&2
    else
      set_env_value "$key" "$current"
    fi
  fi
}

prompt_secret_if_missing HF_TOKEN true
prompt_secret_if_missing GEMINI_API_KEY false

required_values=(SMARTREC_INTERNAL_TOKEN POSTGRES_PASSWORD MINIO_USER MINIO_PASSWORD MINIO_ROOT_USER MINIO_ROOT_PASSWORD SMARTREC_MODELS_DIR SMARTREC_HF_CACHE_DIR)
for key in "${required_values[@]}"; do
  value="${!key:-}"
  if [[ -z "$value" || "$value" == replace-* ]]; then
    echo "Missing required $key in $ENV_FILE. Fill the placeholder and rerun." >&2
    exit 1
  fi
done

verify_gpu_driver() {
  command -v nvidia-smi >/dev/null || { echo "nvidia-smi is required." >&2; return 1; }
  nvidia-smi
  local gpu_name cuda_compat
  gpu_name="$(nvidia-smi --query-gpu=name --format=csv,noheader | head -n1)"
  cuda_compat="$(nvidia-smi | sed -n 's/.*CUDA Version: *\([0-9][0-9.]*\).*/\1/p' | head -n1)"
  if [[ "$gpu_name" != *"RTX 5080"* ]]; then
    echo "Expected RTX 5080; detected '$gpu_name'." >&2
    return 1
  fi
  if [[ -z "$cuda_compat" ]] || ! python3 -c \
    'import sys; a=tuple(map(int,sys.argv[1].split("."))); sys.exit(0 if a >= (12,8) else 1)' \
    "$cuda_compat"; then
    echo "Detected CUDA driver compatibility '${cuda_compat:-unknown}'; require 12.8+." >&2
    return 1
  fi
}

if [[ "$SKIP_ENV" == false ]]; then
  echo "[1/3] Installing/verifying Docker Engine and NVIDIA Container Toolkit..."
  ./deploy/gpu/setup_env.sh
else
  echo "[1/3] Skipping host package installation; verifying NVIDIA driver/GPU..."
  verify_gpu_driver
fi

echo "[2/3] Preparing model weights and Hugging Face cache..."
sudo mkdir -p "$SMARTREC_MODELS_DIR" "$SMARTREC_HF_CACHE_DIR" /opt/smartrec
sudo mkdir -p /opt/smartrec/model-tools
sudo chown -R "$(id -un)":"$(id -gn)" \
  "$SMARTREC_MODELS_DIR" "$SMARTREC_HF_CACHE_DIR" /opt/smartrec/model-tools
./deploy/gpu/download_models.sh

compose=(docker compose --env-file "$ENV_FILE" -f docker-compose.yml -f docker-compose.gpu.yml)
if ! docker info >/dev/null 2>&1; then
  if sudo docker info >/dev/null 2>&1; then
    compose=(sudo docker compose --env-file "$ENV_FILE" -f docker-compose.yml -f docker-compose.gpu.yml)
  else
    echo "Docker daemon is not available to this user or via sudo." >&2
    exit 1
  fi
fi

echo "[3/3] Building and starting SmartRec GPU stack..."
if [[ "$NO_BUILD" == true ]]; then
  "${compose[@]}" up -d
else
  "${compose[@]}" up -d --build
fi

sleep 5
"${compose[@]}" ps
nvidia-smi
echo "SmartRec GPU deployment setup finished."
