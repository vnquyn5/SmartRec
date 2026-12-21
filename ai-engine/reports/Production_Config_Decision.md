# SmartRec Production Configuration Decision — AI

**Status:** PROVISIONAL; EVIDENCE REQUIRED before production acceptance.

**Scope:** WP-04 / SCRUM-193 / SCRUM-500.

**Actual deployment configuration verified:** No.

## Decision

Retain the current source default `qwen2.5:7b-instruct-q4_K_M` through the existing Ollama-compatible `LocalLLMClient` path as the provisional primary local model. Keep the explicitly supported Qwen 3B Q4 model as a resource-constrained candidate for controlled comparison. Do not change the active model, production environment, runtime, or inference path based on the evidence available in this package.

The 7B Q4 tag is already quantized. A second quantization step is not proposed. No evidence supports moving to vLLM, changing CUDA/PyTorch, activating LoRA, or declaring either Qwen size quality-accepted. No Gemini comparison, GPU/server run, or model inference was performed in WP-04.

## Source evidence available

| Evidence | Repository observation | Decision use / limitation |
|---|---|---|
| `ai-engine/.env.example` | Source template names `qwen2.5:7b-instruct-q4_K_M`, local Ollama endpoint, whisper.cpp Large-v3-Turbo Q5, CTranslate2 CPU/int8 fallback, and OCR CPU | Describes an example source configuration only; does not establish a deployed environment |
| `ai-engine/app/services/llm_runtime_config.py` | Supports Qwen 3B and 7B model identifiers and pinned configuration versions | Configuration version is an identifier/config contract, not a weights checksum or proof weights are installed |
| `ai-engine/app/services/local_llm_client.py` | Uses Ollama `/api/generate`; passes temperature/max token parameters and `keep_alive=0`; captures available token counts and inference duration | Confirms existing local adapter behavior only; no client invocation in WP-04 |
| `ai-engine/reports/AI_Performance_Optimization_Report.md` and three `performance_artifacts/*.json` | Historical explainability/evidence-consistency microbenchmarks on synthetic data, Python 3.11.16, Apple M2, 8 logical CPUs, 8 GB RAM; model inference/GPU/persistence excluded | Not a model-quality, inference, end-to-end Job, GPU, or server benchmark |
| Historical evidence consistency P50 | Small 1 evidence/1 action: 0.5036 → 0.3839 ms; medium 100/8: 28.8359 → 9.8926 ms; large 400/32: 414.1928 → 75.9834 ms | Supports only the local synthetic evidence-consistency optimization; source artifacts cite revision `5c1d01c` |
| `ai-engine/app/services/meeting_summary_evidence.py` | Existing request-scoped evidence reuse/cache | No evidence of cross-job/context cache or cache invalidation by prompt/model version |

The historical report's remaining microbenchmarks include JSON/schema validation, evidence assessment, explainability construction, and synthetic combinations of those steps. They do not measure full media upload-to-render or model inference.

## Candidate decision matrix

| Candidate | Current decision | Evidence required before promotion |
|---|---|---|
| Qwen 2.5 7B Q4 / Ollama | Retain as provisional source default | Representative A/B quality, latency, throughput, memory and concurrency on target server; exact weights/runtime identity |
| Qwen 2.5 3B Q4 / Ollama | Keep as constrained-resource comparison candidate | Same pinned dataset/prompts and acceptance metrics; quantify quality/resource tradeoff |
| Quantization | No additional quantization proposed | Compare verified model artifacts and runtime support only if memory constraints require it; preserve quality gate |
| Faster-whisper / whisper.cpp | Retain current source configuration for measurement | Target hardware compatibility, representative WER/CER, stage latency, throughput, RAM/VRAM and concurrency |
| Evidence/context cache | Measure before design | Cache key must include immutable prompt/model configuration; define invalidation, request/job isolation, data retention and correctness checks |
| Batching/worker concurrency | Not implemented or selected | Queue wait, throughput, memory contention, failure isolation and latency under representative concurrency |
| GPU/runtime change | Not selected | Server GPU model/VRAM, driver and CUDA compatibility, container/runtime matrix, OCR/STT/LLM coexistence and measured quality/performance |

The current local client unloads the Ollama model after inference (`keep_alive=0`) to reduce memory competition with later STT/diarization work. Any resident model cache or batching proposal must measure that tradeoff on the target deployment and account for concurrent GPU consumers.

## WP-05 evidence required

Before treating a production configuration as final, record:

1. Target server GPU make/model, VRAM, driver, CUDA/runtime versions, CPU, RAM, storage, and container/runtime packaging.
2. Exact installed model artifact/tag and source, model checksum if the artifact can be verified, Ollama/runtime versions, and pinned configuration values.
3. Frozen representative workload and dataset permissions, ground truth, output schema, prompt release, and model configuration.
4. Per-stage and end-to-end Job latency, queue wait, throughput, success/failure counts, input/output token source, and RAM/VRAM under expected concurrency.
5. Local 7B vs 3B and approved Gemini comparison with preserved failures and metric denominators; cost only with verified usage and pricing inputs.
6. QA quality thresholds from Jira/Master Plan and a reviewer decision; no threshold is invented here.

No production `.env`, compose file, active model selector, prompt, model registry, CUDA/PyTorch dependency, or runtime was changed for this decision.
