# Full-pipeline benchmark executor

The executable client is `ai-engine/benchmarks/full_pipeline_executor.py`. It
reuses the Backend contracts in source: `POST /api/auth/login`,
`POST /upload/check-duplicate`, `POST /upload/presign`, an unauthenticated
presigned object `PUT`, `POST /upload/complete`,
`POST /meetings/{id}/process`, `GET /jobs/{id}`, and
`GET /meetings/{meetingId}/jobs/{jobId}/results`. The Backend context path is
`/api/v1`; configure the base URL outside the dataset manifest. Presigned upload
origins must be explicitly allowlisted in the HTTP transport. Signed URLs are
kept in memory only, and redirects are rejected.

## Modes and data boundary

- `DRY_RUN` is the default and makes no network request or media read.
- `MOCK` requires an injected mock transport and mock credential provider. It
  accepts only checksum-verified `SYNTHETIC_TEST_FIXTURE` media and writes
  `MOCK_FIXTURE` result artifacts. The test transport does not contact SmartRec.
- `REAL` runs the existing real-execution preflight and stops before credentials
  or HTTP transport. It remains blocked because trusted dataset approval, an
  approved isolated target verifier, and a per-run pinned pipeline/provider
  contract are not integrated. A manifest field such as
  `external_provider_approved` is not an independent approval.

No credential comes from a manifest or CLI argument. The HTTP transport disables
environment proxies, restricts API calls to the configured Backend origin,
restricts object uploads to configured HTTPS origins, caps response bodies at
2 MiB, and rejects redirects. Mutation calls are never
retried after an ambiguous outcome. The client records Meeting/MediaFile/Job
identities and pending object keys for manual follow-up; it performs no cleanup.

The client's hard limits are 50 samples, 5,000 requests, 60 polls per Job, a
one-hour run, 30 seconds per request, 100 MiB per fixture, and 500 MiB of media
per run. Missing Job/stage evidence remains UNKNOWN. Raw transcript, summary,
Action Item text, auth tokens, and signed URLs are not written to result or
report files. Machine-readable result artifacts are validated by the existing
`ingest_full_pipeline_results()` contract and adapted to the existing
`evaluation_report.py` JSON, Markdown, and CSV outputs. Reports have unique run
names and refuse overwrite. The report contains no empirical quality or
performance scores from mock API responses.

The current inventory reports 0 eligible real benchmark videos out of 50.
There is no trusted ground truth for WER/CER, DER, OCR, summary, or Action Item
quality measurement. The authorized results API exposes persisted Backend
stage outcomes, the Job's prompt/model configuration pins, recorded provider
outcomes, and counts of persisted result components. The executor stores
these bounded fields separately from its finer AI evaluation stage list.
Backend stages such as `FFMPEG`, `WEBRTC`, `PYANNOTE`, and `OUTPUT` are not
treated as equivalent to ASR, OCR, context, LLM, validation, or artifact
publication outcomes. Those finer stage outcomes remain `UNKNOWN` when the API
does not record them. A completed Job and present result components therefore
do not produce a successful full-pipeline sample or verified provenance.

The existing Local synthetic path remains unchanged. Gemini's existing Java
adapter is part of policy-controlled fallback; there is no isolated explicit
provider endpoint or per-run pinned evaluation arm. `DenyAllGeminiFallbackPolicy`
remains in force, and this executor never calls Local LLM, Gemini, or model
inference.

## Database-backed E2E prerequisites

Before an actual API run, owners still need to confirm all of the following:

- Select the canonical WP-06C.2 object-registry migration and reconcile it with
  `20261031_object_registry_and_state_machine.sql` and V3/V4 variants. The two
  candidate migrations have conflicting foreign-key semantics; do not merge
  them together.
- Verify migration history and the existing WP-02 migration in an isolated
  database, with an approved migration mechanism and compatible Registry FKs.
- Provide isolated PostgreSQL, MinIO bucket, and Redis namespace; configure the
  Backend/AI runtimes and a dedicated File Access Token Secret.
- Provide an approved isolated test account/authority and separately approved
  dataset, ground truth, target identity, and explicit run authorization.
- Provide an explicit authorized evaluation-arm contract and record the finer
  AI pipeline stage outcomes, pipeline/schema identifiers, and prompt/model
  fingerprints required for complete provenance.

No migration, database, Redis, MinIO, application service, model, or dataset was
started or contacted while preparing this client.

To run the safe preflight:

```sh
cd ai-engine
PYTHONPATH=. .venv/bin/python -m benchmarks.full_pipeline_executor \
  --manifest reports/your_manifest.json \
  --output-dir /absolute/path/to/results
```

The CLI defaults to `DRY_RUN`. It does not perform `REAL` execution; that path
is fail-closed until the approval and target-verification contracts are supplied.
