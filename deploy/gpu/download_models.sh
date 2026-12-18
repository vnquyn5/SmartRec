#!/usr/bin/env bash
set -Eeuo pipefail

MODELS_ROOT="${SMARTREC_MODELS_DIR:-/opt/smartrec/models}"
HF_ROOT="${SMARTREC_HF_CACHE_DIR:-/opt/smartrec/hf_cache}"
WHISPER_DIR="$MODELS_ROOT/faster-whisper-large-v3"
OCR_ROOT="$MODELS_ROOT/paddleocr"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

mkdir -p "$WHISPER_DIR" "$OCR_ROOT/PP-OCRv6_medium_det" \
  "$OCR_ROOT/PP-OCRv6_medium_rec" "$HF_ROOT/hub"

if [[ ! -x /opt/smartrec/model-tools/bin/hf ]]; then
  python3 -m venv /opt/smartrec/model-tools
  /opt/smartrec/model-tools/bin/pip install --upgrade huggingface_hub
fi

if [[ -n "${HF_TOKEN:-}" ]]; then
  export HF_TOKEN
fi

echo "Downloading Systran/faster-whisper-large-v3 to $WHISPER_DIR"
/opt/smartrec/model-tools/bin/hf download Systran/faster-whisper-large-v3 \
  --local-dir "$WHISPER_DIR"

for file in model.bin config.json tokenizer.json; do
  [[ -s "$WHISPER_DIR/$file" ]] || {
    echo "ERROR: required Whisper file missing: $WHISPER_DIR/$file" >&2
    exit 1
  }
done
compgen -G "$WHISPER_DIR/vocabulary.*" >/dev/null || {
  echo "ERROR: no vocabulary.* file found in $WHISPER_DIR" >&2
  exit 1
}
model_bytes="$(stat -c '%s' "$WHISPER_DIR/model.bin")"
model_gib="$((model_bytes / 1024 / 1024 / 1024))"
echo "Whisper model.bin size: $model_bytes bytes (~${model_gib} GiB)"
if (( model_bytes < 2 * 1024 * 1024 * 1024 )); then
  echo "ERROR: model.bin is unexpectedly small (expected about 3 GB)." >&2
  exit 1
fi

download_ocr_model() {
  local name="$1"
  local target="$OCR_ROOT/$name"
  local archive="$TMP_DIR/${name}_infer.tar"
  local url="https://paddleocr.bj.bcebos.com/models/PP-OCRv6/${name}_infer.tar"
  echo "Downloading $name"
  curl --fail --location --retry 3 --output "$archive" "$url"
  tar -xf "$archive" --strip-components=1 -C "$target"
  for file in inference.json inference.pdiparams inference.yml; do
    [[ -s "$target/$file" ]] || {
      echo "ERROR: $name archive missing $file after extraction" >&2
      exit 1
    }
  done
}

download_ocr_model PP-OCRv6_medium_det
download_ocr_model PP-OCRv6_medium_rec

if [[ -z "${HF_TOKEN:-}" ]]; then
  echo "HF_TOKEN is empty; skipped gated Pyannote cache download."
  echo "Set HF_TOKEN and rerun to cache pyannote/speaker-diarization-3.1."
else
  export HF_HOME="$HF_ROOT"
  /opt/smartrec/model-tools/bin/python -c \
    'import os; from huggingface_hub import snapshot_download; snapshot_download("pyannote/speaker-diarization-3.1", token=os.environ["HF_TOKEN"])'
fi

echo "Model preparation complete. HF cache root: $HF_ROOT"
echo "If Pyannote caching was skipped, obtain access and rerun with HF_TOKEN set."
