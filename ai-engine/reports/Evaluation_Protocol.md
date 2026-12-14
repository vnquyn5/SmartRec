# SmartRec Evaluation Protocol

**Status:** TOOLING VERIFIED; empirical benchmark NOT RUN.

**Scope:** WP-04/WP-05E/WP-06A.1/WP-06A.2, SCRUM-191, SCRUM-395, SCRUM-396, SCRUM-397, SCRUM-400, SCRUM-401, SCRUM-402, SCRUM-494, SCRUM-534, SCRUM-545, SCRUM-546.

## 1. Purpose and limits

This protocol defines a reproducible dataset manifest, an offline mock A/B harness, metric calculators, run comparison, error labels, and machine-readable reporting. Mock remains the default and paired A/B accepts mock adapters only. WP-06A.1 added a separate Local-only execution path restricted at runtime to the checksum-pinned synthetic fixture and an approved loopback endpoint. That path was verified with a mocked transport and CLI dry-run; no Ollama inference, Gemini call, or actual benchmark was run.

The paired runner is LLM-level only: each arm receives the same transcript/OCR context and output schema. It does not accept media for a full-pipeline run. A 50-video evaluation, hardware measurements, quality acceptance, and a final empirical report remain NOT RUN until eligible data, labels, permissions, provider approvals, and the target environment are available.

## 2. Dataset and permissions

Create a versioned `smartrec.evaluation.dataset.v1` JSON manifest. Every sample declares its stable ID, input type, local JSON artifact reference, provenance, annotation status, ground-truth kinds, usage permission, external-provider approval, and applicable metrics. References use `relative/path.json#sample_id`; paths must remain inside the manifest directory and symlinks are rejected. Optional SHA-256 is verified against the referenced input file.

Metrics that require labels accept only `VALIDATED_GROUND_TRUTH` or `SYNTHETIC_EXPECTED`. `HUMAN_REVIEWED` alone is not ground truth. Internal benchmark permission and external-provider permission are separate: an external run requires `APPROVED_INTERNAL` plus `external_provider_approved=true`. Neither grants training, retention, or report-sharing permission. Missing/unknown permission remains ineligible. Paired A/B stays mock-only; the isolated Local-only path accepts only the pinned synthetic fixture.

The checked-in fixture under `tests/fixtures/evaluation/` has two synthetic LLM-context samples and expected Action Item labels. It is a contract fixture, not a quality dataset. Do not add meeting media or sensitive transcripts to this repository.

## 3. Prompt/model pinning and paired runs

The runner uses the existing `app.services.prompt_registry.render_prompt` release contract and the existing `MeetingSummary` schema plus `normalize_and_validate_local_summary` validator. It does not modify or activate a prompt. The existing internal `/prompt/test` route remains the mock-output validation entry point for release checks and never calls a model.

For a run, provide explicit provider, model identifier, model version when verified, model configuration version, inference parameters, prompt identifier/version, and output schema version. Unknown model versions stay null. The runner hashes the rendered prompt and records source revision plus whether the working tree was clean. It never records raw model output or evidence text in the result artifact; output is represented by SHA-256.

For mock prompt-release comparisons, run the same manifest twice with the same mock arms and pinned prompt release inputs. `compare_runs()` rejects different dataset ID/version, reports right-minus-left metric deltas only where both values exist, and counts paired sample/provider contexts using a prompt-independent context fingerprint. The exact input fingerprint still changes when the rendered prompt changes. Deltas are descriptive and are not statistical significance or acceptance claims. Local-only synthetic runs cannot be compared with this function.

Provider failures remain attached to their arm. The runner does not fallback between providers. Paired A/B rejects non-mock adapters before loading the manifest. The explicit Local-only entry point independently checks the pinned synthetic fixture, frozen configuration, request bound, timeout, and endpoint before invocation; it does not create a Gemini arm.

## 4. Metrics and calculation rules

| Metric | Protocol | Missing/invalid behavior | WP-04 measurement |
|---|---|---|---|
| WER | NFKC, casefold, Unicode letter/digit tokens split on whitespace; punctuation omitted; Levenshtein edits/reference token count | Missing prediction/reference and empty reference are UNAVAILABLE | Calculator verified synthetically; no transcript labels |
| CER / OCR CER | NFKC, casefold, whitespace removed, punctuation retained; Levenshtein edits/reference characters | Missing values and empty reference are UNAVAILABLE | Calculator verified synthetically; no OCR labels |
| OCR exact match | NFKC, casefold, leading/trailing and repeated whitespace normalized; punctuation retained | Missing values and empty reference are UNAVAILABLE | Calculator verified synthetically; no OCR labels |
| DER | Zero collar, overlap policy REJECT, maximum-overlap one-to-one speaker mapping; report miss/false alarm/confusion | Missing labels are UNAVAILABLE; overlapping segments are INVALID_INPUT | Calculator verified synthetically; no speaker references |
| Action Item precision/recall/F1 | Exact NFKC/casefold title plus whitespace normalization; duplicate titles matched one-to-one in source order; aggregate micro counts | Zero denominators remain null where undefined; empty/missing inputs are never coerced to quality zero | Synthetic expected labels only |
| Assignee/deadline accuracy | Exact-title matched pairs only; assignee casefold comparison; deadline exact value comparison | No matched labelled fields is UNAVAILABLE | Synthetic expected labels only |
| Evidence reference validity | Count predicted short references inside the per-sample allowlist | No references is UNAVAILABLE; invalid references score zero for those references and are retained as observations | Synthetic context only |
| JSON/schema validity | JSON parse, then existing strict `MeetingSummary` DTO and normalization/reference validation | Not reached after a preceding parse failure; invalid output stays FAILED | Mock contract tests |
| Summary reviewer rubric | Rating utility accepts explicit 1–5 reviewer/approved/synthetic labels | The runner reports UNAVAILABLE until a rating is bound to the exact generated output and run | No reviewer rating collected |
| Latency/tokens/cost | Requires actual provider telemetry and verified pricing inputs | UNAVAILABLE for mock runs; no mock time is called inference latency | NOT RUN |

The WER whitespace token rule is the selected reproducible convention; it is not language-specific Vietnamese word segmentation. No bounding-box OCR detection metric is provided because the repository has no box annotations.

## 5. Error analysis and conditional work

The taxonomy includes ASR transcription, code-switching/glossary, speaker attribution, OCR detection/recognition, missing Action Items, assignee/deadline, JSON/schema, unsupported claims, evidence, context truncation, prompt/model compatibility, runtime/API, and missing telemetry. Automated observations report only symptoms supported by output or runner events; they do not infer root cause. A cause is `VERIFIED` only when an explicit verification method is supplied.

ASR adaptation (SCRUM-401) remains `CONDITIONAL_NOT_TRIGGERED` until representative WER baseline/target, pretrained/glossary optimization evidence, approved data, and separate training approval exist. LoRA/PEFT (SCRUM-402) remains `CONDITIONAL_NOT_TRIGGERED` until validated Action Item labels, task precision/recall and targets, prompt/context optimization evidence, approved data, and separate training approval exist. The gates only report eligibility and never start training.

## 6. Mock run and artifacts

From `ai-engine/`, run:

```sh
PYTHONPATH="$PWD" ./.venv/bin/python -m benchmarks.run_synthetic_evaluation \
  --output-dir /private/tmp/smartrec-evaluation
```

The command writes UUID-named JSON, Markdown, and CSV reports only to the explicit output directory. It labels the run `MOCK_EVALUATION`; harness duration is not model latency. Repeated runs do not overwrite historical report artifacts.

Focused validation uses the existing virtual environment and excludes the full AI Engine suite:

```sh
PYTHONPATH="$PWD" ./.venv/bin/pytest -q \
  tests/test_evaluation_manifest.py tests/test_evaluation_metrics.py \
  tests/test_evaluation_runner.py tests/test_conditional_poc_gates.py \
  tests/test_evaluation_taxonomy.py tests/test_prompt_registry.py \
  tests/test_full_pipeline_results.py tests/test_evaluation_preflight.py \
  tests/test_local_llm_client.py tests/test_internal_llm_routes.py \
  tests/test_local_synthetic_execution.py tests/test_local_llm_evaluation_adapter.py \
  tests/test_dataset_readiness_artifacts.py
```

The report generator emits JSON, Markdown, and CSV. CSV contains safe per-sample metric rows without raw prompt/output fields; cells that begin with spreadsheet formula characters are escaped. Local-only reports use separate labels and filenames, explicitly record Gemini as `NOT_RUN`, and cannot be passed to `compare_runs()`. Report writers refuse to overwrite an existing run artifact. PDF generation is pending: no approved existing PDF exporter is available, so no PDF dependency is installed. Do not present a mock or Local-only synthetic report as `A_B_Evaluation_Result.pdf`, production acceptance, or a final benchmark result.

## 7. Server-run acceptance checklist (NOT RUN in WP-04)

- [ ] Approved and versioned dataset with 50 eligible meetings for SCRUM-545.
- [ ] Validated transcript, speaker, OCR, summary-review, and Action Item labels for each requested metric.
- [ ] Internal data-use permission and explicit Gemini/external-provider approval for every external sample.
- [ ] Frozen prompt/model/model-configuration versions; verified model versions and inference parameters.
- [ ] Target GPU/server, CPU, RAM/VRAM, storage, driver, runtime, and concurrency recorded.
- [ ] Media-level/full-pipeline vs LLM-level scope explicitly selected and implemented for the run.
- [ ] Real adapters separately reviewed and enabled with preflight isolation; no silent provider fallback.
- [ ] Actual latency/token/usage telemetry and verified pricing inputs, if cost is reported.
- [ ] Metric denominators, failed samples, invalid labels, and missing values reviewed by QA.
- [ ] JSON/Markdown/PDF deliverables reviewed; reviewer/QA acceptance recorded.

## 8. WP-06A.1 Local synthetic execution boundary

`benchmarks/evaluation_authorization.py` authorizes only the canonical two-sample synthetic fixture by repository identity and pinned SHA-256 values for the manifest and both JSON artifacts. It binds a single-use runtime grant to the sample context, model/config, prompt/schema, inference parameters, timeout, and endpoint. Manifest permission text alone is not authorization.

`benchmarks/local_llm_evaluation_adapter.py` reuses `LocalLLMClient`, the trusted system prompt, Prompt Guardrail, evidence allowlist, and `MeetingSummary` validation. The scoped transport disables environment proxies and redirects and requires the fixed loopback endpoint. `run_local_synthetic_evaluation()` is the runtime caller. Its tests use an injected HTTP session; this verifies the adapter/client path, not inference. The 7B Qwen model remains the primary candidate and 3B remains an explicit model selection. Model tag identity does not claim a verified weights checksum.

Real meeting data, arbitrary fixture paths, Gemini, and external providers remain fail-closed. The real execution preflight still requires trusted approval/provenance verification. The Local-only run reports one arm and Gemini `NOT_RUN`; mock A/B behavior remains unchanged. No production callback, usage write, or active model configuration is performed by this evaluation path.

Gemini remains a Backend Java fallback contract. `DenyAllGeminiFallbackPolicy` denies by default, and no isolated explicit-provider benchmark contract exists. No Gemini client was added to Python and no Java authorization, redaction, fallback, or routing policy was changed.

`benchmarks/full_pipeline_results.py` validates synthetic fixture result artifacts against a local media manifest, including dataset identity, exact sample coverage, verified fixture media checksums, input fingerprints, required stage outcomes, and pipeline/config identity. REAL result ingestion remains blocked until trusted approval/provenance verification exists. It is an ingestion contract only; it does not launch the Worker, contact Backend/Redis/MinIO, read meeting records, or run media inference.

## 9. WP-06A.2 dataset readiness

The metadata-only inventory and blank annotation template are in [Dataset_Readiness_Inventory.md](Dataset_Readiness_Inventory.md), [benchmark_candidate_inventory.json](benchmark_candidate_inventory.json), and [templates/evaluation_ground_truth_template.json](templates/evaluation_ground_truth_template.json). The 11 files under the local POC input directory are unverified file candidates, not 11 verified meetings. Their media bytes were not opened or hashed. No candidate has verified internal/external/training permission or validated ground truth.

The checked-in fixture contains two synthetic LLM-context samples with expected Action Item labels. They are useful for contract tests only and do not count toward the video requirement. There are zero eligible real benchmark videos; the gap to 50 is 50.

Keep per-metric eligibility separate. A missing OCR label must not erase an otherwise valid WER or Action Item denominator. Existing manifest validation enforces unique IDs, metric/input compatibility, declared ground-truth kinds, checksum format, and artifact path/key boundaries. Existing metric code preserves missing references as unavailable and rejects unsupported DER overlap with zero collar. The inventory report records data that still needs approval, reviewer annotation, checksum verification after approval, and QA decisions. No metric thresholds or coverage quotas are set by this package.
