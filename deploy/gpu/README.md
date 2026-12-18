# GPU server integration contract

## Single-host Ubuntu 24.04 / RTX 5080 deployment

### Quick Start (1 lệnh)

Từ bất kỳ thư mục nào trong repository, chạy:

```bash
./deploy/gpu/setup.sh
```

Lần đầu script tạo `deploy/gpu/.env.gpu` từ mẫu và hỏi `HF_TOKEN` nếu chưa có;
`GEMINI_API_KEY` là tùy chọn khi Gemini fallback đang tắt. Điền các placeholder
credential còn lại trong file env và chạy lại. Dùng `--skip-env` khi Docker và
NVIDIA Container Toolkit đã cài; `--no-build` để khởi động lại mà không build.
File `.env.gpu` được đặt quyền riêng tư (`0600`) và không được commit.

### Các bước thủ công

Run these commands from the repository root on the GPU server. The NVIDIA
driver must be installed first and report CUDA compatibility 12.8 or newer.

```bash
chmod +x deploy/gpu/*.sh
sudo bash deploy/gpu/setup_env.sh
cp deploy/gpu/.env.gpu.example deploy/gpu/.env.gpu
${EDITOR:-nano} deploy/gpu/.env.gpu
```

Fill the required secrets in `deploy/gpu/.env.gpu`; set a Hugging Face token
that has accepted the Pyannote model terms. Prepare all weights and cache:

```bash
set -a
source deploy/gpu/.env.gpu
set +a
sudo mkdir -p "$SMARTREC_MODELS_DIR" "$SMARTREC_HF_CACHE_DIR"
sudo chown -R "$USER":"$USER" /opt/smartrec
deploy/gpu/download_models.sh
```

The model script downloads CTranslate2 `Systran/faster-whisper-large-v3`,
official PP-OCRv6 detection/recognition inference archives, and the gated
Pyannote pipeline when `HF_TOKEN` is set. It validates the required files and
checks Whisper `model.bin` is at least 2 GiB (expected about 3 GB). Review the
license/terms and provide valid model access before use.

Validate then build and start the GPU stack:

```bash
docker compose --env-file deploy/gpu/.env.gpu \
  -f docker-compose.yml -f docker-compose.gpu.yml config --quiet
docker compose --env-file deploy/gpu/.env.gpu \
  -f docker-compose.yml -f docker-compose.gpu.yml up -d --build
```

Compose mounts the model tree read-only at `/models` and Hugging Face cache at `/hf_cache`.
Whisper uses CUDA `int8_float16`; OCR and Pyannote remain on CPU by config.
The HF cache stays writable because Pyannote may fetch component models when
loading the pipeline. The current GPU Dockerfile installs PaddleOCR CPU
dependencies. If primary weights are absent, run `download_models.sh` again
before starting.

This contract is separate from the CPU-only VPS Compose stack. It does not start
the GPU server, expose an endpoint, or assign network addresses.

- Provision private DNS names for Redis, MinIO, the AI Engine, and the Backend
  callback. Resolve them only through the approved VPN/VPC; do not put IP
  literals in deployment configuration.
- Permit only the GPU server to reach Redis TCP 6379 and MinIO HTTPS 443 over
  the private network. Redis requires its dedicated password. Do not expose its
  port on a public interface.
- Issue a separate MinIO service account scoped to the exact SmartRec buckets
  and required object operations. Do not use the MinIO root account on GPU.
- Set `REDIS_PASSWORD` for Celery broker/result URLs and the AI Engine's direct
  Redis-backed runtime configuration store.
- Set the AI Engine private endpoint to `https://ai.smartrec.vpn.internal` and
  its existing `BACKEND_BASE_URL` callback setting to
  `https://smartrec.vpn.internal/api/v1` after private DNS and trusted TLS
  certificates exist. On Backend, set `AI_ENGINE_BASE_URL` to the AI endpoint.
- Send the rotatable `SMARTREC_INTERNAL_TOKEN` only in the existing internal
  authentication header. Never place it in a URL, log, or frontend build arg.
- Redis and MinIO remain separate services on the VPS. The GPU host connects
  through the private interface; the VPS Compose stack does not contain an AI
  Engine or model volumes.
- Keep `SMARTREC_LLM_ENABLED=false` until a separate GPU acceptance run passes.
  AI Semantic Mapping is currently **FAIL** and is not release-ready.

Before enabling the connection, confirm TLS trust, firewall source restrictions,
credential scope/rotation, callback authentication, and a tested recovery path.
