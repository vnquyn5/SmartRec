# SmartRec Evaluation Protocol

**Status:** TOOLING VERIFIED; empirical benchmark NOT RUN.

**Scope:** WP-04, SCRUM-191, SCRUM-396, SCRUM-397, SCRUM-494, SCRUM-534, SCRUM-545, SCRUM-546.

## 1. Purpose and limits

This protocol defines a reproducible dataset manifest, an offline mock A/B harness, metric calculators, run comparison, error labels, and machine-readable/Markdown reporting. WP-04 runs only deterministic mock adapters against synthetic fixtures. It does not call Ollama, Gemini, ASR, OCR, Backend callbacks, or production usage persistence.

The runner is LLM-level only: each arm receives the same verified transcript/OCR context and output schema. It does not accept media for a full-pipeline run. A 50-video evaluation, hardware measurements, quality acceptance, and a final empirical report remain NOT RUN until the dataset, labels, permissions, provider approvals, and target environment are available.

## 2. Dataset and permissions

Create a versioned `smartrec.evaluation.dataset.v1` JSON manifest. Every sample declares its stable ID, input type, local JSON artifact reference, provenance, annotation status, ground-truth kinds, usage permission, external-provider approval, and applicable metrics. References use `relative/path.json#sample_id`; paths must remain inside the manifest directory and symlinks are rejected. Optional SHA-256 is verified against the referenced input file.

Metrics that require labels accept only `VALIDATED_GROUND_TRUTH` or `SYNTHETIC_EXPECTED`. `HUMAN_REVIEWED` alone is not ground truth. External approval requires an explicit `APPROVED_INTERNAL` permission declaration. The WP-04 runner remains mock-only even when those fields are set; its external call count is always zero.

The checked-in fixture under `tests/fixtures/evaluation/` has two synthetic LLM-context samples and expected Action Item labels. It is a contract fixture, not a quality dataset. Do not add meeting media or sensitive transcripts to this repository.

## 3. Prompt/model pinning and paired runs

The runner uses the existing `app.services.prompt_registry.render_prompt` release contract and the existing `MeetingSummary` schema plus `normalize_and_validate_local_summary` validator. It does not modify or activate a prompt. The existing internal `/prompt/test` route remains the mock-output validation entry point for release checks and never calls a model.

For a run, provide explicit provider, model identifier, model version when verified, model configuration version, inference parameters, prompt identifier/version, and output schema version. Unknown model versions stay null. The runner hashes the rendered prompt and records source revision plus whether the working tree was clean. It never records raw model output or evidence text in the result artifact; output is represented by SHA-256.

To compare prompt releases, run the same manifest twice with the same model arms and pinned prompt release inputs. `compare_runs()` rejects different dataset ID/version, reports right-minus-left metric deltas only where both values exist, and counts paired sample/provider contexts using a prompt-independent context fingerprint. The exact input fingerprint still changes when the rendered prompt changes. Deltas are descriptive and are not statistical significance or acceptance claims.

Provider failures remain attached to their arm. The runner does not fallback between providers. Non-mock adapters are blocked before invocation, and requesting `execution_mode="REAL"` raises `EvaluationBlocked`.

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

The command writes a UUID-named JSON result and Markdown report only to the explicit output directory. It labels the result `MOCK_EVALUATION`; harness duration is not model latency. Repeated runs do not overwrite historical report artifacts.

Focused validation uses the existing virtual environment and excludes the full AI Engine suite:

```sh
PYTHONPATH="$PWD" ./.venv/bin/pytest -q \
  tests/test_evaluation_manifest.py tests/test_evaluation_metrics.py \
  tests/test_evaluation_runner.py tests/test_conditional_poc_gates.py \
  tests/test_evaluation_taxonomy.py tests/test_prompt_registry.py \
  tests/test_internal_llm_routes.py
```

The report generator emits JSON and Markdown. PDF generation is pending: the current environment has no approved existing PDF exporter, so no PDF dependency is installed. Do not present a mock report as `A_B_Evaluation_Result.pdf`, production acceptance, or a final benchmark result.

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
