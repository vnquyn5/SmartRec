# Báo cáo phân tích codebase AI Engine SmartRec

**Phạm vi:** thư mục `ai-engine/`, dependency/configuration liên quan và các điểm giao tiếp cần đối chiếu với Backend Java. Tài liệu phản ánh source/config đang có trong repository tại thời điểm 01-12-2026. Không chạy test, không khởi động worker, không gọi dịch vụ/model và không đọc giá trị secret trong `.env`.

## 1. Executive Summary

AI Engine là Python service gồm FastAPI, Celery task processing qua Redis, các service/pipeline cho media/audio, diarization, STT, OCR và contract LLM nội bộ. API server khởi chạy bằng Uvicorn; `/internal/jobs/{job_id}/enqueue` gọi task Celery `smartrec.process_audio_job`. Task xử lý đồng bộ từng job qua worker pipeline và gọi Backend bằng HTTP để lấy metadata, heartbeat, gửi stage callback, STT transcript và OCR metadata. Backend giữ quyền sở hữu job lifecycle.

Luồng Celery chính có bốn stage: `FFMPEG`, `WEBRTC`, `PYANNOTE`, `OUTPUT`. Trong `OUTPUT`, worker chạy Faster-Whisper STT, OCR cho video `.mp4`/`.mkv`, rồi tùy chọn gọi AI Router của Backend để tạo phần LLM enrichment. Backend gọi ngược các endpoint FastAPI `/api/v1/internal/llm/prepare`, `/generate`, `/validate`; Python LLM client gọi Ollama-compatible `/api/generate`. Không tìm thấy Gemini client/provider hoạt động trong AI Engine.

Dependency declarations nêu Python 3.11 trong Dockerfile, FastAPI/Celery/Redis, Faster-Whisper, Pyannote, PyTorch và PaddleOCR. Docker CPU pin PyTorch 2.11.0; Docker GPU dùng wheel CUDA 12.8 nhưng comment trong Dockerfile ghi cấu hình chưa được kiểm thử inference thực tế. OCR được cài trong Dockerfile CPU; Dockerfile GPU không cài `requirements_ocr.txt`. Source có logic dọn Pyannote/Whisper device memory và tracking CPU/RAM/VRAM; đây là code đã triển khai, nhưng trạng thái GPU thực tế không được xác minh trong lượt phân tích.

Không có thư mục prompt riêng; prompt LLM nằm trong Python source. Không tìm thấy cấu hình formatter/linter/CI. Test files có trong `ai-engine/tests/` nhưng không chạy. `app/pipelines/` chứa module riêng, nhưng không thấy production import path sử dụng chúng; luồng job hiện dùng `app/services/*` và `app/workers/redis_job_worker.py`. `archive/legacy_celery/` là code lưu trữ, không phải task được đăng ký bởi Celery app hiện hành.

## 2. AI Engine Directory Structure

```text
ai-engine/
├── app/
│   ├── adapters/          # base, api_adapter, local_adapter, whisper_adapter
│   ├── api/               # routes.py, internal_llm_routes.py
│   ├── core/              # config, logging, exceptions, path security, model registry
│   ├── pipelines/         # audio_pipeline.py, nlp_pipeline.py, vision_pipeline.py
│   ├── schemas/           # audio, diarization, STT, local LLM, meeting summary
│   ├── services/          # audio, STT, diarization, OCR, LLM, callback, storage, artifacts
│   ├── tasks/             # audio_job_task.py
│   ├── tracking/          # resource/token tracking, contracts, SQLite storage
│   ├── workers/           # redis_job_worker.py, processing_errors.py
│   ├── celery_app.py
│   └── main.py
├── archive/legacy_celery/ # tasks.py, celery_app.py, audio_tasks.py
├── poc/                   # webrtc_ans_poc.py
├── tests/                 # API, Celery, audio, STT, diarization, OCR, LLM, tracking
│   └── fixtures/          # controlled_clean_transcript.json
├── Dockerfile             # Python 3.11 CPU image; installs OCR + AI requirements
├── Dockerfile.gpu         # Python 3.11/CUDA worker image
├── Dockerfile.ocr         # OCR smoke-test image
├── model_registry.json
├── requirements.txt
├── requirements_ai.txt
├── requirements_ocr.txt
└── README.md
```

Các thư mục quan trọng không tồn tại: không có `prompts/`, `config/` riêng, hay package tên `diarization/`; prompt nằm ở `app/services/meeting_summary_prompt.py`, schema diarization ở `app/schemas/`, implementation chính ở `app/services/`. `app/pipelines/audio_pipeline.py`, `nlp_pipeline.py`, `vision_pipeline.py` có trong repository nhưng không có import production nào được tìm thấy; route audio và worker dùng `app/services/audio_pipeline.py`.

## 3. Technology Stack

| Technology | Version/configuration xác định được | Purpose | Status |
|---|---|---|---|
| Python | `3.11-slim` trong Dockerfiles; README cũng ghi Python 3.11 | Runtime | Configured; runtime đang chạy không được xác minh |
| FastAPI | `>=0.110.0` | HTTP API | Declared và import/dùng trong `main.py`, routers |
| Uvicorn | `>=0.28.0` | ASGI server | Declared; Dockerfile chạy `uvicorn app.main:app` |
| Celery | `celery[redis]>=5.4.0` | Background task processing | Declared/configured và task đang đăng ký trong `app/tasks/audio_job_task.py` |
| Redis | Python package `redis>=5.0.0`; Compose image `redis:7-alpine` | Celery broker/result backend | Configured; worker dùng URLs từ Settings/Compose |
| Faster-Whisper | `1.1.1` | STT bằng CTranslate2 | Declared và được import trong adapter; Compose mặc định chọn `faster-whisper-small` |
| Whisper / whisper.cpp | Không có package OpenAI Whisper pin trong requirements | STT alternative | `whisper.cpp` adapter tùy chọn gọi binary ngoài qua subprocess; binary/model không nằm trong source |
| Pyannote.audio | `4.0.7` | Speaker diarization/VAD | Declared và `Pipeline.from_pretrained` được dùng |
| PyTorch / TorchAudio | requirements: `>=2.11,<3`; Docker CPU/GPU pin `2.11.0` | Inference cho Pyannote | Declared và dùng; native runtime version không được xác minh |
| TorchCodec | requirements: `>=0.12,<1`; Docker pin `0.16.0` | Audio decode support | Declared/cài trong Docker; hoạt động runtime chưa xác minh |
| PaddleOCR / PaddlePaddle | `paddleocr==3.7.0`, `paddlepaddle==3.2.0` | OCR keyframes | Declared; import lazy và service gọi `PaddleOCR`; model weights cần mount ngoài |
| Gemini | Không thấy dependency/client/config trong `ai-engine` | LLM provider | Not found as an AI Engine provider |
| Local LLM / Ollama-compatible | Không có SDK riêng; `requests>=2.31.0`; Compose cấu hình model local | Meeting summary inference | Đang implement qua HTTP `/api/generate`; service và endpoint dùng trong code |
| Pydantic | Không pin trực tiếp; FastAPI kéo dependency và `pydantic-settings>=2.2.0` được khai báo | Validation/schema | Import/dùng trong request/response models |
| OpenCV | requirements chung `opencv-python-headless==4.10.0.84`; OCR requirements `opencv-contrib-python==4.10.0.84` | Image/keyframe processing | Declared; Docker CPU loại headless khi cài OCR để tránh cài cả hai `cv2` distributions |
| FFmpeg | `ffmpeg-python>=0.2.0` khai báo; binary cài trong Docker | Media conversion/extraction | Binary được gọi bởi service; import `ffmpeg-python` trực tiếp không xác minh được |
| NumPy / SciPy / SoundFile / noisereduce | Requirements có range, không pin chính xác | Audio/image utilities | Declared; một số được import trong services |
| MinIO Python SDK | `minio>=7.2.0` | Object storage | Declared; `Minio` client dùng trong storage services |
| ChromaDB | requirements entry bị comment; Compose có `chromadb/chroma:latest` | Vector DB | Compose service được khai báo; active runtime usage trong Python không tìm thấy |
| `psutil` | `>=7.2.2` | Resource monitoring | Declared; ResourceCollector dùng khi package có mặt |
| `pytest` | Không khai báo trong requirements được rà soát | Test runner | Test files có; tool/configuration chưa được khai báo trong AI Engine |

Các phiên bản trong `requirements.txt` phần lớn là lower bound/range, không phải resolved lock versions. Không có `pyproject.toml`, `setup.py`, `Pipfile`, `poetry.lock` hoặc `uv.lock` trong `ai-engine/`. Dockerfile CPU cài Torch/TorchAudio 2.11.0 và TorchCodec 0.16.0; GPU Dockerfile cài Torch/TorchAudio 2.11.0 từ CUDA 12.8 wheel index và TorchCodec 0.16.0 CPU wheel. `.env.example` chỉ được rà soát tên biến; không đưa giá trị secret vào báo cáo.

### Dependency declarations so với runtime path

- `requirements_ai.txt` và `model_registry.json` ghi model diarization `pyannote/speaker-diarization-3.1` và Faster-Whisper; runtime service thực sự nạp Pyannote qua `DiarizationRuntimeManager` và tạo Whisper adapter từ environment.
- `model_registry.json` có trạng thái enabled/disabled nhưng `ModelRegistry` không được import từ production source tìm thấy; registry không phải nguồn lựa chọn model runtime đã xác minh.
- `requirements_ocr.txt` được cài bởi Dockerfile CPU, nhưng không có trong Dockerfile GPU hoặc Dockerfile chính GPU path. Compose GPU worker do đó chưa có dependency PaddleOCR được cài từ các file đó.
- `requirements.txt` có `ffmpeg-python`, nhưng implementation FFmpeg được rà soát dùng wrapper/subprocess; không tìm thấy import trực tiếp package `ffmpeg`.
- `requirements.txt` không cài `pytest`; việc test files chạy được trong môi trường developer chưa được xác minh.

## 4. AI Engine Architecture

FastAPI là API/control surface: health, media utility routes, Celery enqueue và contract LLM. Celery app sử dụng Redis broker/result backend; task `process_audio_job` gọi worker processor đồng bộ. Worker phối hợp services, schemas, MinIO và các HTTP callback tới Backend. Model loading nằm trong service/adapter riêng, không phải một model server framework chung.

```mermaid
flowchart TD
    Backend[Spring Boot Backend] -->|POST /internal/jobs/{id}/enqueue| FastAPI[FastAPI]
    FastAPI -->|Celery delay(job_id)| Broker[(Redis broker)]
    Broker --> Celery[Celery worker]
    Celery --> JobWorker[redis_job_worker.process_job]
    JobWorker --> Storage[MinIO StorageClient]
    JobWorker --> Media[FFmpeg + WebRTC audio services]
    JobWorker --> Diar[Pyannote diarization runtime]
    JobWorker --> ASR[Faster-Whisper adapter]
    JobWorker --> OCR[PaddleOCR + keyframe pipeline]
    JobWorker -->|heartbeat / stage callback / STT / OCR| Backend
    Backend -->|prepare / generate / validate| LLMAPI[FastAPI internal LLM router]
    LLMAPI -->|HTTP /api/generate| Ollama[Local LLM endpoint]
    JobWorker -->|POST /internal/jobs/{id}/ai-result| Backend
    Celery --> Result[(Redis result backend)]
```

`app/pipelines/` modules exist, nhưng current worker path khởi tạo `AudioPipelineOrchestrator` từ `app/services/audio_pipeline.py`, gọi `speaker_labeling_service`, `run_stt_for_job` và `publish_job_ocr`. Không tìm thấy storage/database riêng cho AI result; artifacts media/OCR được lưu trên MinIO, checkpoints trong job workspace cục bộ, resource tracking ghi SQLite.

## 5. FastAPI Endpoints

Router `audio_router` được mount dưới `/api/v1`; LLM router dưới `/api/v1`; internal job router mount trực tiếp ở root. Vì vậy enqueue là `/internal/jobs/{job_id}/enqueue`, không có `/api/v1` prefix. `/health` cũng ở root.

| Method | Endpoint | Purpose | Request → Response | Validation / auth | Source |
|---|---|---|---|---|---|
| GET | `/health` | Health probe | none → `status`, `service` JSON | Không auth trong route | `app/main.py` |
| POST | `/internal/jobs/{job_id}/enqueue` | Enqueue Celery job | UUID path + token header → `{jobId, taskId, status}` | `X-Internal-Token`, HMAC compare; 401 nếu thiếu/sai | `app/api/routes.py` |
| POST | `/api/v1/audio/extract` | Trích xuất/chuẩn hóa media sang 16 kHz mono WAV | `AudioExtractionRequest` → `AudioExtractionResponse` | Pydantic path/16k/mono check; file error 404, lỗi khác 500 | `app/api/routes.py`, `app/schemas/audio_schemas.py` |
| POST | `/api/v1/audio/chunk` | Chia audio và tạo manifest khi cần | `AudioChunkRequest` → `AudioChunkResponse` | Path và chunk duration validation; 404/500 | Cùng files |
| POST | `/api/v1/audio/noise-suppression` | ANS noise suppression | `AudioANSRequest` → `AudioANSResponse` | Level 0..3; HTTP errors 400/404/422/500 | Cùng files |
| POST | `/api/v1/audio/echo-cancellation` | AEC | `AudioAECRequest` → `AudioAECResponse` | Path validation; 400/404/422/500 | Cùng files |
| POST | `/api/v1/audio/pipeline/process` | Validate → AEC/ANS → quality check | `AudioPipelineRequest` → `AudioPipelineResponse` | Path/job validation; unsuccessful quality/status trả 422 | Cùng files |
| POST | `/api/v1/audio/diarize` | Diarization/VAD standalone endpoint | `AudioDiarizationRequest` → `DiarizationExportPayload` | Safe read/write path; 400/403/404/422/500 | `app/api/routes.py`, `app/schemas/diarization_schemas.py` |
| POST | `/api/v1/internal/llm/prepare` | Tạo prompt/evidence contract cho inference | `PrepareInferenceRequest` → `PrepareInferenceResponse` | Internal token; LLM enabled; transcript evidence bắt buộc | `app/api/internal_llm_routes.py`, `app/schemas/local_llm.py` |
| POST | `/api/v1/internal/llm/generate` | Gọi local model, validate/repair summary | `LocalInferenceRequest` → `LocalInferenceResponse` | Internal token, LLM enabled, evidence refs; 502/503 khi model lỗi | Cùng files |
| POST | `/api/v1/internal/llm/validate` | Validate output có sẵn (kể cả fallback output) | `ValidateInferenceRequest` → `ValidatedInferenceResponse` | Internal token, LLM enabled, deterministic schema/evidence validation | Cùng files |

Không tìm thấy FastAPI endpoint nhận worker callback/progress; callback đi từ Python ra Backend. Không tìm thấy endpoint riêng `/stt`, `/ocr` hay `/jobs/{id}/execute`; STT/OCR là worker stages. Audio utility routes trả response của service trực tiếp và không enqueue Celery task.

### Một số contract chính

- `PrepareInferenceRequest`: `contractVersion`, `requestId`, `jobId`, `meetingId`, `taskType`, `evidence[]`; `taskType` là `MEETING_ANALYSIS`. Evidence có `sourceType`, `sourceId`, optional `speakerId`, `startTimeMs`, `endTimeMs`, `text`.
- `LocalInferenceRequest`: contract/job IDs, `systemPrompt`, `prompt`, `allowedSourceRefs`, `evidence`, `temperature` mặc định 0.1 và `maxTokens` mặc định 2048 (giới hạn 1..8192).
- `LocalInferenceResponse`: contract/job IDs, `provider=LOCAL`, `modelIdentifier`, `status=SUCCESS`, `result: MeetingSummary`, token metadata và processing time.
- Các internal LLM schemas cấm field ngoài schema (`extra="forbid"`) và dùng aliases camelCase cho contract JSON.

## 6. Celery Tasks / Workers

| Task | Queue | Input | Processing | Output | Retry | Source |
|---|---|---|---|---|---|---|
| `smartrec.process_audio_job` | Celery default queue; không tìm thấy task routing/queue name riêng | `job_id: str` | Gọi `app.workers.redis_job_worker.process_job(job_id)` | Dict status/result hoặc lỗi task | `autoretry_for=(RetryableProcessingError,)`, exponential backoff, jitter, tối đa 5 retries, backoff cap 300s | `app/tasks/audio_job_task.py`, `app/celery_app.py` |

Celery app khai báo Redis broker từ `CELERY_BROKER_URL` (default settings `redis://localhost:6379/0`) và result backend `CELERY_RESULT_BACKEND` (default `/1`); include task module `app.tasks.audio_job_task`. Cấu hình runtime: `task_track_started=True`, `task_acks_late=True`, `task_acks_on_failure_or_timeout=True`, `worker_prefetch_multiplier=1`, `task_reject_on_worker_lost=False`. Không thấy `task_time_limit`/`soft_time_limit` trong app configuration.

`docker-compose.yml` khai báo service `ai-worker` chạy Celery với concurrency biến môi trường (default 1), nhưng service nằm trong profile `docker-worker-compat`, không được bật bởi `docker compose up` thông thường. README khuyến nghị một Celery worker native trong `ai-engine/.venv` cho hybrid local mode, và cảnh báo không chạy native worker cùng Docker worker trên cùng queue. Compose GPU override chỉ cấu hình `ai-worker` với Dockerfile GPU. Đây là cấu hình/docs; worker đang chạy thực tế không được xác minh.

Celery task là một pipeline job đơn khối; không thấy task riêng cho Pyannote-only, STT-only hoặc OCR-only được đăng ký. `archive/legacy_celery/` chứa code cũ nhưng không nằm trong `Celery(... include=["app.tasks.audio_job_task"])` hiện hành.

## 7. AI Processing Pipeline

### 7.1. Job stages

| Stage | Implementation | Input | Output | Source |
|---|---|---|---|---|
| `FFMPEG` | Tải media từ MinIO, validate path/format, FFmpeg extract/normalize | Object media của job | `01_normalized_16k.wav`, 16 kHz mono | `app/workers/redis_job_worker.py`, `app/services/audio_extractor.py`, `app/services/ffmpeg_wrapper.py` |
| `WEBRTC` | `AudioPipelineOrchestrator`; xử lý pipeline audio AEC/ANS và quality gate | WAV chuẩn hóa; worker truyền `reference_path=None` | `02_cleaned.wav` và quality result | `app/services/audio_pipeline.py`, `app/services/audio_aec.py`, `app/services/audio_ans.py` |
| `PYANNOTE` | Pyannote VAD/diarization, speaker labeling/embeddings; chunk audio dài theo nhánh worker | Clean WAV | `03_diarization.json`, speaker timeline/segments | `app/services/diarization_runtime.py`, `speaker_diarizer.py`, `speaker_labeling_service.py`, worker |
| `OUTPUT` | Chuẩn hóa diarization timeline; STT; OCR có điều kiện cho `.mp4`/`.mkv`; LLM enrichment optional; callback stage | Clean WAV, diarization, video nếu supported | Transcript callback; slide metadata/object; optional `aiResult`; callback SUCCESS/FAILED | `app/services/stt_job_integration.py`, `multimodal_pipeline.py`, `callback_client.py`, worker |

Worker đọc `currentStage` và `successfulStages` từ heartbeat/Backend, kiểm tra artifacts cục bộ cần cho resume và tái chạy stage nếu artifact/settings không còn khớp. Worker tải media từ MinIO vào job workspace. Comment trong worker ghi nhánh diarization chunk audio dài hơn 15 phút (900 giây); không suy ra các bước ngoài code.

STT dùng Faster-Whisper theo backend mặc định, ngôn ngữ mặc định `vi`, beam size 5, word timestamps được yêu cầu nhưng segment boundaries cho transcript lấy từ ASR segments và speaker alignment service. Transcript payload được gửi riêng sang Backend. OCR chỉ được gọi với đuôi video `.mp4` hoặc `.mkv`, sau khi STT đã hoàn tất. LLM enrichment bị điều khiển bởi `SMARTREC_LLM_ENABLED`; failure ở nhánh này được ghi là `AI_ENRICHMENT_FAILED`/`AI_ENRICHMENT_DISABLED` và có thể vẫn hoàn thành core OUTPUT không có `aiResult`.

### 7.2. Pipeline diagram

```mermaid
flowchart TD
    Job[Backend Job: jobId, meetingId, objectKey] --> Download[MinIO download to workspace]
    Download --> FFMPEG[FFMPEG: extract + normalize 16 kHz mono]
    FFMPEG --> WEBRTC[WEBRTC: audio pipeline / quality gate]
    WEBRTC --> PYANNOTE[PYANNOTE: VAD + diarization + speaker timeline]
    PYANNOTE --> OUTPUT[OUTPUT stage]
    OUTPUT --> ASR[Faster-Whisper STT + speaker alignment]
    ASR --> Transcript[POST transcript callback to Backend]
    ASR --> VideoCheck{Media .mp4 or .mkv?}
    VideoCheck -->|yes| Keyframes[Keyframe extraction + PaddleOCR]
    Keyframes --> MinIO[Upload OCR artifact/keyframes to MinIO]
    MinIO --> SlideCallback[POST slide metadata to Backend]
    VideoCheck -->|no| LLMCheck
    SlideCallback --> LLMCheck{LLM enrichment enabled?}
    LLMCheck -->|yes| BackendRouter[POST Backend AI Router]
    BackendRouter -->|Backend calls prepare/generate/validate| LLM[FastAPI local LLM contract]
    LLM --> Ollama[Ollama-compatible local model]
    BackendRouter --> LLMCheckResult[Optional aiResult]
    LLMCheck -->|no| Complete[OUTPUT callback]
    LLMCheckResult --> Complete
```

## 8. Backend - AI Engine Communication

### 8.1. Overview

1. Backend POST `/internal/jobs/{job_id}/enqueue` đến FastAPI với `X-Internal-Token`; FastAPI gọi Celery `.delay(job_id)` và trả `jobId`, `taskId`, `status=QUEUED`.
2. Celery worker GET `/jobs/{jobId}` từ Backend với internal token để lấy status/meeting/object metadata, rồi gọi heartbeat để lấy quyền execution/current stage/successful stages.
3. Worker POST heartbeat định kỳ với `X-Execution-Id` + `X-Internal-Token`, đồng thời gửi stage callback tới `/jobs/{jobId}/callback`.
4. Worker gửi transcript riêng tới `/internal/stt/callback`, slide metadata tới `/meetings/{meetingId}/slides/metadata`, và có helper gửi AI usage tới `/internal/ai-usage`.
5. Trong OUTPUT, worker gọi Backend `/internal/jobs/{jobId}/ai-result` với body `{}` và execution headers. Backend AI Router sau đó gọi các Python internal LLM endpoints. Python worker không gọi trực tiếp LLM endpoints trong luồng này.
6. Backend vẫn là nơi cập nhật trạng thái job/database và phát progress cho client. Python gửi heartbeat/stage callback, không gửi WebSocket event trực tiếp.

### 8.2. API contracts

| Method | Endpoint | Direction | Payload/headers | Response / behavior | Source |
|---|---|---|---|---|---|
| POST | `/internal/jobs/{job_id}/enqueue` | Backend → FastAPI | Path UUID; `X-Internal-Token` | `{jobId, taskId, status: QUEUED}` | `app/api/routes.py` |
| GET | `/jobs/{jobId}` | Worker → Backend | Header `X-Internal-Token` | JSON metadata dùng `meetingId`, `objectKey`, `stage/status` | `app/workers/redis_job_worker.py` |
| POST | `/jobs/{jobId}/heartbeat` | Worker → Backend | `X-Internal-Token`, `X-Execution-Id`; body rỗng | Worker đọc `executionAllowed`, `currentStage`, `successfulStages` và control state | Worker / Backend controller |
| POST | `/jobs/{jobId}/callback` | Worker → Backend | JSON stage/status/error/segments/optional aiResult; execution/token headers | 2xx được coi là callback giao thành công; lỗi retry tối đa 3 lần trong client | `redis_job_worker.py`, `services/callback_client.py` |
| POST | `/internal/stt/callback` | Worker → Backend | JSON `TranscriptPayload`; token và optional execution ID header | Transcript segments được Backend persist; 4xx không retry trong callback client | `services/stt_job_integration.py`, `services/callback_client.py` |
| POST | `/meetings/{meetingId}/slides/metadata` | Worker → Backend | JSON `{slideId, meetingId, jobId, timestampMs, objectKey, ocrText, keywords}`; token/execution headers | Upload object trước, sau đó gửi metadata; 4xx permanent (trừ 408/429) | `services/multimodal_pipeline.py`, `services/callback_client.py` |
| POST | `/internal/ai-usage` | Worker helper → Backend | JSON payload, token header | `send_ai_usage` retries; call-site trong app không tìm thấy | `services/callback_client.py` |
| POST | `/internal/jobs/{jobId}/ai-result` | Worker → Backend AI Router | Body `{}`; token + execution ID headers | JSON inference result dùng làm optional `aiResult` cho OUTPUT callback | `services/callback_client.py` |
| POST | `/api/v1/internal/llm/prepare` | Backend → FastAPI | `PrepareInferenceRequest`, token header | Prompt, evidence allowlist, schema/contract versions | `api/internal_llm_routes.py` |
| POST | `/api/v1/internal/llm/generate` | Backend → FastAPI | `LocalInferenceRequest`, token header | `LocalInferenceResponse`; local model result đã validate | Cùng files |
| POST | `/api/v1/internal/llm/validate` | Backend → FastAPI | `ValidateInferenceRequest`, token header | `ValidatedInferenceResponse` | Cùng files |

### 8.3. Callback payloads đã xác minh

Stage callback được tạo trong worker với các field sau; `executionId` được truyền qua HTTP header, không nằm trong JSON tạo tại đây:

```json
{
  "stage": "OUTPUT",
  "status": "SUCCESS",
  "errorCode": null,
  "errorMessage": null,
  "segments": [{"speakerLabel": "...", "startTime": 0.0, "endTime": 1.0}]
}
```

`segments` và `aiResult` chỉ có khi tương ứng được cung cấp; code set error code fallback `RETRYABLE_PROCESSING_ERROR` khi status `FAILED` nhưng không có error code, và marker enrichment cho OUTPUT SUCCESS. `executionId` cũng được Backend nhận từ `X-Execution-Id`.

STT callback Pydantic contract:

```json
{
  "meetingId": "UUID",
  "processingJobId": "UUID",
  "success": true,
  "language": "vi",
  "modelName": "whisper",
  "segments": [{
    "speakerId": "optional UUID",
    "speakerLabel": "optional string",
    "attributionStatus": "ATTRIBUTED",
    "startTimeMs": 0,
    "endTimeMs": 1000,
    "text": "..."
  }]
}
```

`speakerLabel` được bỏ khỏi serialized segment nếu absent; `attributionStatus` được bỏ khi bằng `ATTRIBUTED`. Schema cấm extra fields và kiểm tra timestamps/segment text. OCR metadata payload được xây trong `publish_job_ocr`; keyframe ảnh và `ocr.postprocessed.json` được upload MinIO trước khi callback slide.

### 8.4. Communication diagram

```mermaid
sequenceDiagram
    participant B as Spring Backend
    participant F as FastAPI
    participant R as Redis/Celery
    participant W as Celery Worker
    participant M as MinIO
    participant L as Local LLM endpoint
    B->>F: POST /internal/jobs/{id}/enqueue + token
    F->>R: process_audio_job.delay(jobId)
    R->>W: Deliver task(jobId)
    W->>B: GET /jobs/{id} + token
    W->>B: POST heartbeat + executionId/token
    W->>M: Download media / upload OCR artifacts
    W->>B: POST stage callback
    W->>B: POST /internal/stt/callback
    W->>B: POST slide metadata (video path only)
    W->>B: POST /internal/jobs/{id}/ai-result + {}
    B->>F: POST /internal/llm/prepare
    B->>F: POST /internal/llm/generate
    F->>L: POST /api/generate
    L-->>F: Model output + metadata
    F-->>B: Validated local LLM response
    B-->>W: AI Router result
    W->>B: Final OUTPUT callback with optional aiResult
```

## 9. Model Configuration

| AI component | Model/library/provider | Configuration found | Status/source |
|---|---|---|---|
| STT default backend | Faster-Whisper 1.1.1 / CTranslate2 | `STT_BACKEND` default `faster-whisper`; Compose default ID `faster-whisper-small`; mounted `WHISPER_MODEL_PATH`; language `vi`, beam 5; device `WHISPER_DEVICE`, compute `WHISPER_COMPUTE_TYPE`; local-files-only model load | Active worker code path; actual mounted weights/runtime not verified |
| STT supported models | `faster-whisper-small`, `medium`, `large-v3` | Adapter has allowed model IDs/version mapping; Compose chooses small | Configured support in `whisper_adapter.py` |
| Optional STT alternative | `whisper.cpp` external CLI | `STT_BACKEND=whisper.cpp`, model file, binary, threads, timeout, device, optional CPU fallback | Implemented adapter path; binary/model availability not verified |
| Diarization | `pyannote/speaker-diarization-3.1`, `pyannote.audio==4.0.7` | `HF_TOKEN`; `DIARIZATION_DEVICE`/`pyannote_device` accepts auto/cuda/mps/cpu; auto detects CUDA→MPS→CPU; optional speaker counts/timeline/smoothing settings | Source uses `Pipeline.from_pretrained` and moves pipeline to selected device |
| OCR detection | `PP-OCRv6_medium_det` via PaddleOCR 3.7.0 | Detection model directory env; device defaults `cpu`; local weights required when configured | Service implementation exists; dependencies only installed in CPU Dockerfile |
| OCR recognition | `PP-OCRv6_medium_rec` via PaddleOCR 3.7.0 | Recognition model directory env; CPU options include MKLDNN/threads settings | Service implementation exists; weights mounted externally |
| Meeting summary LLM | Qwen 2.5 3B local model via Ollama-compatible HTTP API | Compose default model `qwen2.5:3b-instruct-q4_K_M`; `LOCAL_LLM_ENDPOINT` `/api/generate`; generation temperature/max tokens from request; `keep_alive=0`, `stream=false` | Active FastAPI LLM client; host Ollama availability not verified |
| Gemini/external LLM | None found as a Python provider | No Gemini dependency/client in AI Engine requirements or production call path | Not found; local LLM service has no provider routing |
| Model registry | JSON entries for Pyannote, Faster-Whisper and PaddleOCR | `enabled`/`disabled`, version/runtime/device fields | File and loader class exist; production use not verified (no production import found) |

Pyannote embedding extraction is represented in diarization output schemas/service; embeddings status may be `COMPLETED`, `PARTIAL`, `FAILED` or `NOT_AVAILABLE`. Worker persists diarization artifacts locally and releases shared Pyannote model before STT/OCR stages.

## 10. Error Handling, Retry and GPU Resource Management

### 10.1. Error handling

| Exception/failure | Trigger | Handling | Retry | Source |
|---|---|---|---|---|
| FastAPI `HTTPException` | Auth, validation/business guard, route failure | Framework response `{"detail": ...}` with route-selected HTTP status | None unless client retries | `app/api/routes.py`, `internal_llm_routes.py` |
| Pydantic validation error | Invalid request schema/field | FastAPI validation response (422 default) | No app retry | `app/schemas/*.py` |
| Unexpected Python exception | Unhandled API exception | Global handler logs request method/path + traceback, returns generic 500 `detail.status=FAILED`, `detail.message=Internal server error` | No API retry | `app/core/exceptions.py` |
| `NonRetryableProcessingError` | Invalid input/state, unsupported format, deterministic artifacts | Worker reports stage FAILED to Backend and returns failed result | No Celery autoretry | `app/workers/processing_errors.py`, `redis_job_worker.py` |
| `RetryableProcessingError` | Transient infra/callback/model failure | Raised from worker for Celery autoretry | Celery backoff/retries | Same files, `app/tasks/audio_job_task.py` |
| `LocalLLMError` | Config, transport, HTTP, timeout, malformed/truncated model response | LLM route maps to 502 or 503 and logs bounded categories | One schema-repair generation attempt; no generic transport retry in client | `services/local_llm_client.py`, `api/internal_llm_routes.py` |
| Diarization runtime exceptions | Missing/invalid HF token, access denied, inference/load error | Typed exceptions; endpoint maps filesystem/permission/value/unknown to 404/403/400/500; worker classifies stage error | Retry depends on worker error classification | `services/diarization_runtime.py`, `routes.py`, worker |

### 10.2. Retry behavior

- Celery task retries only `RetryableProcessingError`, up to 5 retries, exponential backoff, jitter, maximum backoff 300 seconds.
- `CallbackClient.send_callback()` makes 3 HTTP attempts with 10-second timeout and sleeps 2/5 seconds between attempts; on final failure returns false, and `require_stage_callback()` raises retryable processing error.
- STT callback/AI usage callback helpers also have 3 attempts with delays 2/5/10 seconds; STT returns immediately for most 4xx except 429. `send_ai_usage()` is defined but no application call-site was found.
- OCR metadata callback retries transient request failures; most 4xx (except 408/429) are classified nonretryable.
- Local LLM generation allows at most 2 output attempts: initial generation plus one repair prompt after deterministic validation failure. The API validates/normalizes schema and evidence references. It does not implement a generic retry loop around transport failures.
- Worker treats LLM enrichment as optional: an AI Router error may yield successful core OUTPUT with an enrichment error marker rather than retrying the media pipeline. Execution lease loss is handled separately.
- No Celery task time limit was found. FFmpeg wrapper and model clients have their own configured timeouts.

### 10.3. GPU / VRAM and resource management

- `DiarizationRuntimeManager` is a singleton with initialization/inference locks, lazy Pyannote loading, device selection and CPU fallback if moving the model to the chosen device fails.
- `reset()` deletes the shared pipeline reference, runs `gc.collect()`, then calls `torch.cuda.empty_cache()` or `torch.mps.empty_cache()` when supported. Worker calls model release after diarization and in final cleanup.
- `LocalModelAdapter.unload()` clears predictor reference, runs garbage collection and empties CUDA/MPS cache; `WhisperASRService` exposes context-manager load/unload lifecycle.
- `ResourceCollector` samples CPU/RAM and PyTorch CUDA peak allocation; `ResourceTracker` records job resource measurements and uses a GPU lock where configured. Tracking data is stored in SQLite under the AI Engine data directory, not posted by an active call to Backend.
- Compose GPU override sets Whisper to CUDA with `int8_float16` and keeps diarization on CPU. `Dockerfile.gpu` targets CUDA 12.8 but explicitly says NVIDIA inference needs verification; no GPU/VRAM behavior was verified in this analysis.
- `docker-compose.yml` worker concurrency defaults to 1; Celery app logs recommend native `--pool=solo --concurrency=1`. This is configuration guidance, not proof of the currently running worker concurrency.

## 11. Prompt Management

| Prompt | Purpose | Location | Management method / status |
|---|---|---|---|
| `SYSTEM_PROMPT` | Meeting summary extraction using evidence, citations and strict JSON | `app/services/meeting_summary_prompt.py` | Inline Python constant; returned by `/prepare` |
| `build_meeting_summary_prompt()` | Encode transcript/OCR evidence blocks with generated `S1...` references | Same file | Inline builder; JSON compact encoding; does not truncate verified source text |
| `build_meeting_summary_system_prompt()` | Append schema instructions generated from Pydantic model | Same file | Inline builder; schema source is `MeetingSummary` |
| `ACTION_EXTRACTION_PROMPT` | Action-item extraction instructions | Same file | Constant exists; no active production call-site found |
| `CLASSIFICATION_EXTRACTION_PROMPT` | Decision/proposal/open-issue instructions | Same file | Constant exists; no active production call-site found |

Không có prompt files/directory riêng hoặc prompt registry store được dùng ở runtime. LLM contract có `contractVersion="smartrec.local-llm.v1"` và output `schemaVersion="smartrec.ai.meeting-summary.v1"`; đây là contract/schema versioning, không phải prompt version registry. `model_registry.json` không chứa prompts.

## 12. Configuration and Environment Variables

Các biến dưới đây là tên biến/ý nghĩa; secret values không được trích xuất vào báo cáo.

| Configuration | Purpose | Default/constraint đọc được | Source |
|---|---|---|---|
| `APP_NAME`, `LOG_LEVEL` | Tên service và log level | `smartrec-ai-engine`, `INFO` | `app/core/config.py` |
| `REDIS_HOST`, `REDIS_PORT` | Redis endpoint | `localhost`, `6379` trong Settings | Cùng file; Compose override |
| `CELERY_BROKER_URL`, `CELERY_RESULT_BACKEND` | Celery broker/result store | Redis DB 0/DB 1 trong Settings | Cùng file, `app/celery_app.py` |
| `SMARTREC_INTERNAL_TOKEN` | Xác thực service-service | Secret; không ghi giá trị | Settings, routes, Compose |
| `BACKEND_BASE_URL` | Backend callback base | Docker Compose default trỏ Backend context path `/api/v1` | Worker, Compose |
| `MINIO_ENDPOINT`, `MINIO_ACCESS_KEY`, `MINIO_SECRET_KEY`, `MINIO_BUCKET` | Object storage | Có development defaults trong Settings; credentials bỏ qua | `app/core/config.py`, Compose |
| `SMARTREC_WORKSPACE_ROOT` | Workspace job/artifacts | `/tmp/smartrec_workspace` | Settings, Compose |
| `HF_TOKEN`, `PYANNOTE_MODEL_ID`, `DIARIZATION_DEVICE` | Pyannote/Hugging Face | Model mặc định `pyannote/speaker-diarization-3.1`; device `auto` trong Settings | `app/core/config.py`, `.env.example` |
| `PYANNOTE_TIMELINE_MODE`, turn smoothing/speaker-count vars | Diarization output behavior | raw/exclusive; smoothing default false trong Settings | `.env.example`, config/worker |
| `STT_BACKEND`, `STT_MODEL_ID`, `WHISPER_MODEL_PATH` | Chọn Whisper adapter/model file | backend mặc định `faster-whisper`; Compose ID `faster-whisper-small` | `.env.example`, adapter, Compose |
| `WHISPER_DEVICE`, `WHISPER_COMPUTE_TYPE` | CTranslate2 device/precision | Compose defaults CPU/int8; GPU override CUDA/int8_float16 | Adapter, Compose/GPU override |
| `WHISPER_CPP_BIN`, `WHISPER_CPP_DEVICE`, `WHISPER_CPP_THREADS`, `WHISPER_CPP_TIMEOUT_SECONDS`, CPU fallback | Optional CLI STT backend | binary defaults to `whisper-cli`; timeout defaults in adapter | `.env.example`, `whisper_adapter.py` |
| `OCR_RECOGNITION_MODEL_DIR`, `OCR_DETECTION_MODEL_DIR`, `OCR_DEVICE` | Local PaddleOCR weights/device | Compose model directories; Settings device `cpu` | Settings, Compose, PaddleOCR service |
| `LOCAL_LLM_ENDPOINT`, `LOCAL_LLM_MODEL` | Ollama-compatible API/model | Compose endpoint `/api/generate`, model Qwen 2.5 3B default | Settings, Compose |
| LLM timeouts and debug settings | HTTP timeout and bounded debug capture | connect 5s/read 180s; debug disabled, retention/size limits validated | `app/core/config.py` |
| `SMARTREC_LLM_ENABLED` | Enable LLM endpoints/enrichment | Settings true; Compose defaults true | Settings, Compose |
| `SMARTREC_HEARTBEAT_INTERVAL_SECONDS` | Worker heartbeat | 12 seconds, clamped to at least 5s in worker | `redis_job_worker.py`, Compose |
| `CHROMA_HOST`, `CHROMA_PORT` | Chroma service config | Compose points to Chroma; active use not verified | Settings, Compose |

`app/core/config.py` calls `load_dotenv()` for `ai-engine/.env` before importing services that read `os.environ` at module scope. Dockerfile does not copy `.env`; Compose supplies container environment. Root `.env.example` and `ai-engine/.env.example` serve different scopes. Model weights are mounted read-only from an external host directory; model binaries/weights are not included in `ai-engine/` file inventory.

## 13. Logging and Monitoring

| Component | Implementation | Source |
|---|---|---|
| Logging setup | Python stdlib `logging`; format `timestamp [level] [logger] message`; level from `LOG_LEVEL`; respects existing root handlers | `app/core/logging_config.py` |
| FastAPI startup/lifecycle | Logs initialization and registers global exception handler; hourly task prunes LLM debug captures | `app/main.py` |
| API errors | Unexpected exception logs method/path and traceback; generic 500 body | `app/core/exceptions.py` |
| Worker/task logs | Named worker logger; logs stage start/success/failure, job and callback state | `app/workers/redis_job_worker.py`, `app/celery_app.py` |
| Resource tracking | CPU/RAM and CUDA peak VRAM samples via psutil/PyTorch; SQLite persistence | `app/tracking/collector.py`, `tracker.py`, `storage.py` |
| Health | `GET /health` returns service/status JSON | `app/main.py` |
| Metrics/monitoring integration | Không tìm thấy Prometheus metrics endpoint/exporter hay monitoring client | Source/dependencies inventory |
| AI usage Backend callback | `CallbackClient.send_ai_usage()` helper exists; no call-site in application source found | `app/services/callback_client.py` |

## 14. Code Formatting, Lint and Testing

| Tool | Version/configuration | Purpose | Status |
|---|---|---|---|
| Ruff | Not found | Lint/format | Not found |
| Black | Not found | Format | Not found |
| Flake8 / isort | Not found | Lint/import sorting | Not found |
| mypy / Pyright | Not found | Static typing | Not found |
| pre-commit | Not found | Git hooks | Not found |
| pytest / unittest config | Test files exist; no runner/config/dependency declared in AI Engine manifests found | Unit/integration tests | Tests present; not run |
| CI workflow | Not found under repository `.github`/AI Engine | Automated pipeline | Not found |
| Docker build smoke checks | CPU Dockerfile runs imports and `pip check`; OCR Dockerfile has temporary import smoke command; GPU Dockerfile runs import/CUDA assertion | Image dependency sanity | Configured, not executed in this analysis |

`ai-engine/tests/` có test cho FastAPI/internal LLM, Celery runtime, retry policy, STT/Whisper, diarization, OCR, audio processing, callback, resource tracking và model adapter. Không suy ra test coverage/pass status từ sự tồn tại của test files.

## 15. AI Coding Conventions

| Category | Convention quan sát được | Evidence |
|---|---|---|
| File/module naming | Python module lowercase `snake_case.py` | `app/services/`, `app/api/`, `app/workers/` |
| Class naming | PascalCase cho service, schema, adapter, errors | `LocalLLMClient`, `AudioPipelineOrchestrator`, Pydantic models |
| Function/field naming | Python function/field phần lớn `snake_case`; contract JSON dùng camelCase aliases | `schemas/local_llm.py`, `schemas/stt_schemas.py` |
| Type hints | Dùng rộng rãi `Optional`, `dict/list`, annotations cho input/output; mức độ không hoàn toàn đồng nhất | Services/schemas/workers |
| API schemas | Pydantic BaseModel, Field validators; internal LLM schemas cấm extra fields | `app/schemas/` |
| Async | FastAPI routes có `async def`; blocking audio work được chuyển qua `asyncio.to_thread`; Celery task/worker là synchronous | `app/api/routes.py`, `audio_job_task.py` |
| Error handling | Typed retryable/nonretryable worker exceptions; route-level HTTPException; global 500 handler | `app/workers/processing_errors.py`, `app/core/exceptions.py` |
| Logging | `logging.getLogger` theo module/service; parameterized logging ở nhiều paths | `app/core/logging_config.py`, services |
| Model lifecycle | Lazy loading, adapter wrapper, explicit unload/reset; model weights external path | `diarization_runtime.py`, adapters, config |
| Prompt organization | Inline constants/builders in `meeting_summary_prompt.py`; no prompts folder | `app/services/meeting_summary_prompt.py` |
| Formatting | Indentation thường 4 spaces; không có formatter config để buộc style | Python source; tool config not found |
| Testing | File `test_*.py`, fixture JSON; test framework config/dependency không được khai báo trong manifests đã rà soát | `ai-engine/tests/` |

## 16. Architecture Diagrams

Ba diagram trong các mục 4, 7.2 và 8.4 lần lượt mô tả architecture, pipeline và communication path từ source hiện tại. Các điểm ranh giới quan trọng:

- Redis/Celery là task broker phía AI Engine; Java Backend không gửi trực tiếp Celery message trong Python code mà gọi FastAPI enqueue endpoint.
- STT transcript callback, stage callback và OCR metadata là các HTTP write riêng.
- LLM processing được orchestration qua Backend AI Router; FastAPI cung cấp contract internal LLM và gọi Ollama-compatible local endpoint.
- Không có callback/progress receiver trong AI Engine; progress được worker gửi stage updates về Backend.

## 17. Evidence and Source References

| Finding | Evidence file(s) | Details |
|---|---|---|
| API app/router registration | [`app/main.py`](ai-engine/app/main.py), [`app/api/routes.py`](ai-engine/app/api/routes.py) | Router mount prefixes, health, enqueue/media endpoints |
| Internal LLM endpoints/contracts | [`app/api/internal_llm_routes.py`](ai-engine/app/api/internal_llm_routes.py), [`app/schemas/local_llm.py`](ai-engine/app/schemas/local_llm.py) | Prepare/generate/validate, token checks, schema |
| Celery app/task/retry | [`app/celery_app.py`](ai-engine/app/celery_app.py), [`app/tasks/audio_job_task.py`](ai-engine/app/tasks/audio_job_task.py) | Redis configuration and `autoretry_for` policy |
| Job lifecycle/callbacks | [`app/workers/redis_job_worker.py`](ai-engine/app/workers/redis_job_worker.py), [`app/services/callback_client.py`](ai-engine/app/services/callback_client.py) | Heartbeat, backend GET, stage callback, AI router calls |
| Audio pipeline | [`app/services/audio_pipeline.py`](ai-engine/app/services/audio_pipeline.py), [`app/services/audio_extractor.py`](ai-engine/app/services/audio_extractor.py), [`app/services/audio_ans.py`](ai-engine/app/services/audio_ans.py), [`app/services/audio_aec.py`](ai-engine/app/services/audio_aec.py) | Normalization and WEBRTC services |
| STT contract/adapter | [`app/services/whisper_asr_service.py`](ai-engine/app/services/whisper_asr_service.py), [`app/adapters/whisper_adapter.py`](ai-engine/app/adapters/whisper_adapter.py), [`app/services/stt_job_integration.py`](ai-engine/app/services/stt_job_integration.py), [`app/schemas/stt_schemas.py`](ai-engine/app/schemas/stt_schemas.py) | Model selection, transcript payload and callback |
| Diarization | [`app/services/diarization_runtime.py`](ai-engine/app/services/diarization_runtime.py), [`app/services/speaker_labeling_service.py`](ai-engine/app/services/speaker_labeling_service.py), [`app/schemas/diarization_schemas.py`](ai-engine/app/schemas/diarization_schemas.py) | Pyannote loading, device, outputs |
| OCR/keyframes | [`app/services/multimodal_pipeline.py`](ai-engine/app/services/multimodal_pipeline.py), [`app/services/paddle_ocr_service.py`](ai-engine/app/services/paddle_ocr_service.py), [`app/services/keyframe_extractor.py`](ai-engine/app/services/keyframe_extractor.py) | Video condition, OCR service, metadata callback |
| LLM/prompt/output validation | [`app/services/local_llm_client.py`](ai-engine/app/services/local_llm_client.py), [`app/services/meeting_summary_prompt.py`](ai-engine/app/services/meeting_summary_prompt.py), [`app/services/meeting_summary_json.py`](ai-engine/app/services/meeting_summary_json.py), [`app/schemas/meeting_summary.py`](ai-engine/app/schemas/meeting_summary.py) | Local API payload, inline prompts, deterministic validation |
| Settings/model files | [`app/core/config.py`](ai-engine/app/core/config.py), [`model_registry.json`](ai-engine/model_registry.json), [`app/core/model_registry.py`](ai-engine/app/core/model_registry.py), [`ai-engine/.env.example`](ai-engine/.env.example) | Settings, registry declaration, env names |
| Dependencies and images | [`requirements.txt`](ai-engine/requirements.txt), [`requirements_ai.txt`](ai-engine/requirements_ai.txt), [`requirements_ocr.txt`](ai-engine/requirements_ocr.txt), [`Dockerfile`](ai-engine/Dockerfile), [`Dockerfile.gpu`](ai-engine/Dockerfile.gpu), [`Dockerfile.ocr`](ai-engine/Dockerfile.ocr) | Declared package and build configuration |
| Compose/deployment | [`docker-compose.yml`](docker-compose.yml), [`docker-compose.gpu.yml`](docker-compose.gpu.yml), [`docker-compose.dev.yml`](docker-compose.dev.yml), [`ai-engine/README.md`](ai-engine/README.md) | Services, worker profile, GPU override, documented runtime mode |
| Logging/resource tracking/tests | [`app/core/logging_config.py`](ai-engine/app/core/logging_config.py), [`app/core/exceptions.py`](ai-engine/app/core/exceptions.py), [`app/tracking/`](ai-engine/app/tracking/), [`ai-engine/tests/`](ai-engine/tests/) | Logging/error handling/resource sampling/test file inventory |

## 18. Missing Information / Not Determined

- Không xác minh phiên bản package đã cài thực tế hoặc trạng thái live của FastAPI, Celery, Redis, MinIO, Ollama, ChromaDB, model files, HF access, GPU, CUDA driver hay VRAM.
- Docker GPU cấu hình CUDA 12.8 nhưng source comment nói inference chưa được kiểm thử; không kết luận GPU pipeline chạy thành công.
- Model weights và OCR/Whisper model files không nằm trong AI Engine source inventory; chúng cần được cung cấp/mount từ ngoài.
- Không tìm thấy Gemini implementation trong AI Engine; fallback/provider configuration ở Backend không đồng nghĩa có Gemini client trong Python.
- `send_ai_usage()` tồn tại nhưng không tìm thấy call-site trong application source. ResourceTracker ghi local SQLite; không xác minh đồng bộ dữ liệu đó sang Backend.
- ChromaDB dependency trong requirements bị comment và không tìm thấy production call-site dù Compose/Settings có cấu hình host/port.
- Module `app/pipelines/{audio,nlp,vision}_pipeline.py`, prompt constants action/classification, `ModelRegistry`, API adapter và `archive/legacy_celery/` hiện diện nhưng không tìm thấy production path active sử dụng tương ứng.
- Không có dependency lockfile hoặc cấu hình lint/formatter/CI/test runner trong AI Engine. Test files tồn tại nhưng không được chạy theo phạm vi phân tích.
- Git metadata nằm ở root monorepo, không có Git repository riêng dưới `ai-engine/`. Branch hiện tại là `totalTokens`; merge/review strategy không được xác định. Các sửa đổi tài liệu database và report Backend đã tồn tại trước lần tạo báo cáo này; không có source AI Engine nào được sửa.
