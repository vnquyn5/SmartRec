#!/usr/bin/env bash
set -Eeuo pipefail

if [[ "$(uname -s)" != Linux || "$(. /etc/os-release && echo "$ID:$VERSION_ID")" != "ubuntu:24.04" ]]; then
  echo "This setup script targets Ubuntu 24.04 only." >&2
  exit 1
fi
if [[ "$(uname -m)" != x86_64 ]]; then
  echo "RTX 5080 deployment expects x86_64/amd64." >&2
  exit 1
fi

if ! command -v nvidia-smi >/dev/null 2>&1; then
  echo "Install a Blackwell-capable NVIDIA driver (CUDA compatibility >= 12.8) first." >&2
  exit 1
fi
nvidia-smi
gpu_name="$(nvidia-smi --query-gpu=name --format=csv,noheader | head -n1)"
if [[ "$gpu_name" != *"RTX 5080"* ]]; then
  echo "WARNING: detected GPU '$gpu_name'; expected NVIDIA GeForce RTX 5080." >&2
fi
cuda_compat="$(nvidia-smi | sed -n 's/.*CUDA Version: *\([0-9][0-9.]*\).*/\1/p' | head -n1)"
if [[ -z "$cuda_compat" ]] || ! python3 -c \
  'import sys; a=tuple(map(int,sys.argv[1].split("."))); sys.exit(0 if a >= (12,8) else 1)' \
  "$cuda_compat"; then
  echo "Detected CUDA driver compatibility '${cuda_compat:-unknown}'; require 12.8+." >&2
  exit 1
fi
echo "NVIDIA driver CUDA compatibility: $cuda_compat"

sudo apt-get update
sudo apt-get install -y ca-certificates curl gnupg

# Docker Engine official Ubuntu repository.
sudo install -m 0755 -d /etc/apt/keyrings
curl -fsSL https://download.docker.com/linux/ubuntu/gpg \
  | sudo gpg --dearmor --yes -o /etc/apt/keyrings/docker.gpg
sudo chmod a+r /etc/apt/keyrings/docker.gpg
echo \
  "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.gpg] https://download.docker.com/linux/ubuntu \
  $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list >/dev/null
sudo apt-get update
sudo apt-get install -y docker-ce docker-ce-cli containerd.io \
  docker-buildx-plugin docker-compose-plugin

# NVIDIA Container Toolkit official apt repository.
curl -fsSL https://nvidia.github.io/libnvidia-container/gpgkey \
  | sudo gpg --dearmor --yes -o /usr/share/keyrings/nvidia-container-toolkit-keyring.gpg
curl -fsSL https://nvidia.github.io/libnvidia-container/stable/deb/nvidia-container-toolkit.list \
  | sed 's#deb https://#deb [signed-by=/usr/share/keyrings/nvidia-container-toolkit-keyring.gpg] https://#g' \
  | sudo tee /etc/apt/sources.list.d/nvidia-container-toolkit.list >/dev/null
sudo apt-get update
sudo apt-get install -y nvidia-container-toolkit
sudo nvidia-ctk runtime configure --runtime=docker
sudo systemctl restart docker

sudo docker run --rm --gpus all \
  nvidia/cuda:12.8.0-base-ubuntu24.04 nvidia-smi
