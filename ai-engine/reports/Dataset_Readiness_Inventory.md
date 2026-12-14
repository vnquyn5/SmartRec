# Benchmark Dataset and Ground-truth Readiness

**Status:** DATA COLLECTION REQUIRED; actual benchmark NOT RUN.
**Scope:** WP-06A.2; SCRUM-534, SCRUM-545, SCRUM-546, SCRUM-494, SCRUM-395, SCRUM-396, SCRUM-400, SCRUM-401, SCRUM-402.
**Inventory method:** read-only filesystem metadata. No unapproved media or transcript content was opened, played, copied, transcribed, or hashed.

## Current counts

| Category | Count | Interpretation |
|---|---:|---|
| Synthetic LLM-context samples | 2 | Contract fixtures with synthetic expected Action Item labels; not meeting videos and not real quality evidence. |
| Local POC input media files | 11 | Workspace-local ignored files listed in `benchmark_candidate_inventory.json`; file count does not establish unique meeting count. |
| `.mp4` input paths | 2 | Extension metadata only; meeting identity/content not verified. |
| `.wav` input paths | 8 | Includes POC variants and job-directory copies; derivation/duplicate identity not assessed. |
| `.mp3` input paths | 1 | Extension metadata only. |
| Approved internal benchmark samples | 0 | No verified approval record found. |
| Approved external-provider samples | 0 | No per-sample external-provider approval found. |
| Eligible real benchmark videos | 0 | No sample has verified identity, provenance, approval, media checksum, and required labels. |
| Required eligible meeting videos | 50 | SCRUM-545 requirement. |
| Remaining eligible-video gap | 50 | No unverified POC file is counted toward the target. |

Candidate entries carry safe IDs `POC-MEDIA-001` through `POC-MEDIA-011`. Their recorded relative paths, extensions, and sizes are filesystem metadata. The original media are ignored local files and are not included in the repository. `ai-engine/poc/data/output/` artifacts are not source candidates. A JSON output named as a diarization result was not opened and is not treated as ground truth.

No media SHA-256 was computed. No checked-in evaluation manifest or protocol record associates a media checksum, provenance record, or usage approval with these candidates. Path, filename, extension, size, and existing test references do not establish meeting identity, uniqueness, content, or permission.

## Metric-level readiness

| Metric / task | Current evidence | Real-corpus eligibility | Requirements before measurement |
|---|---|---:|---|
| WER / CER | Existing calculators and synthetic tests; no verified real transcript references. | 0 | Approved source media; reference transcript; language; documented normalization policy; validated provenance. Existing WER uses NFKC, casefold, Unicode letter/digit tokens split on whitespace. This is not Vietnamese word segmentation. CER uses NFKC/casefold and removes whitespace while retaining punctuation. |
| DER | Existing calculator; no verified speaker labels. | 0 | Speaker IDs and start/end milliseconds; overlap observations; validated references. Current metric has zero collar and rejects overlapping reference or prediction segments. Overlap cases remain unsupported/invalid for DER. |
| OCR CER / exact match | Existing string metrics; no verified frame labels. | 0 | Video/frame identity, timestamp, reference text, and relevant source region where available. QA/BA must define how frame labels become the existing aggregate text input. No box-detection metric exists. |
| Summary rubric | Existing 1–5 rating utility; no reviewer ratings tied to a generated output. | 0 | Reviewer rubric for factual correctness, coverage, unsupported claims, evidence consistency, and clarity; bind ratings to output hash and run. No acceptance threshold is set here. |
| Action Item PRF | Two synthetic expected-label examples only. | 0 real; 2 synthetic contexts | Reviewer-validated task title, assignee when present, deadline when present, and evidence references when available. Existing metric uses exact normalized-title matching and one-to-one assignment; this does not measure semantic correctness fully. |
| Assignee / deadline accuracy | Same synthetic expected labels only. | 0 real; 2 synthetic contexts | Validated Action Item labels. Accuracy is computed only on exact-title matched pairs; deadline comparison is exact. |
| JSON / schema / evidence validity | Two synthetic LLM contexts support contract tests. | Not a media-quality result | Keep as software-contract checks; do not count synthetic contexts toward the 50-video corpus. |
| Latency / token telemetry | No actual provider run in this package. | NOT RUN | Actual scoped execution, measured telemetry, pinned environment, and reviewed denominator. Mock duration is not inference latency. |

One sample can be eligible for one metric while remaining pending or inapplicable for another. Missing OCR labels do not remove a valid transcript from WER/CER eligibility. Full-corpus acceptance still requires the sample count and required per-metric coverage agreed by the project owners.

## Coverage matrix to complete after approval

The dimensions below are proposed coverage descriptors for the 50-video corpus. No per-category quota is defined because no approved acceptance criteria specify one.

| Coverage dimension | Current status | Decision/evidence needed |
|---|---|---|
| Meeting duration | UNKNOWN | Approved duration bands and source metadata. |
| Audio quality | NOT ASSESSED | QA rubric and approved listening/measurement workflow. |
| Number of speakers | UNKNOWN | Validated speaker annotations and any requested coverage ranges. |
| Speaker overlap | NOT ASSESSED | Overlap annotations; confirm whether overlap cases are excluded from current DER or need a separately approved metric change. |
| Vietnamese / English / code-switching | UNKNOWN | Language labels and desired language mix. |
| Background noise | NOT ASSESSED | QA rubric and desired coverage; do not infer from filenames. |
| Slides / visual text | UNKNOWN | Approved frame selection policy and keyframe labels. |
| OCR complexity | NOT ASSESSED | Annotation rubric and examples selected by QA after approval. |
| Action Item density | UNKNOWN | Reviewer labels and desired range, if any. |
| Meeting context complexity | NOT ASSESSED | BA/QA rubric and desired mix, if any. |

## Annotation and validation protocol

- Start from [the blank ground-truth template](templates/evaluation_ground_truth_template.json). It contains no annotations or approvals.
- Keep `annotation_status=NONE` until work starts. `HUMAN_REVIEWED` alone does not establish `VALIDATED_GROUND_TRUTH`.
- For STT, preserve full reference text, language, provenance, and the normalization policy. Add segment IDs/timestamps when the metric or error analysis needs them.
- For diarization, use stable speaker IDs and integer millisecond intervals. Record overlap explicitly; the current DER contract rejects overlap with `collar_ms=0` and `overlap_policy=REJECT`.
- For OCR, label frame/keyframe ID, timestamp, text, and source region where available. The existing OCR metrics compare strings, so the aggregation policy must be agreed before scoring.
- For Summary, review the generated output against the five rubric dimensions and bind ratings to its output hash. Model-generated text is never a reference label.
- For Action Items, annotate reviewer-confirmed items, including an empty list only after a reviewer verifies there are none. Keep absent assignee/deadline distinct from unknown values.
- Reuse `DatasetManifest` for stable IDs, provenance, references, declared ground-truth kinds, metric/input compatibility, approval metadata, and input-artifact checksum declarations. Use `load_dataset_manifest()` for path/key/reference validation only after the dataset is cleared for that access.
- Existing metric behavior remains unchanged. Missing labels stay unavailable; invalid timestamps or unsupported overlaps do not become scores. `full_pipeline_results` verifies media checksums for synthetic fixture ingestion; real result ingestion remains blocked pending trusted approval/provenance verification.

## Governance status

Use this checklist for each selected sample. A checked item means a policy owner supplied a reviewable record; it does not mean this WP grants the permission.

- [ ] Source owner and provenance identified and reviewed.
- [ ] Internal benchmark processing and storage explicitly approved.
- [ ] Each external provider named and separately approved per sample, if used.
- [ ] Training/adaptation use separately approved, if proposed.
- [ ] Retention, deletion, and derivative artifact handling approved.
- [ ] Generated report/output sharing scope approved.
- [ ] Approval owner, scope, date, and expiry recorded.

Approval in one category does not imply approval in another. This package creates no approval database, changes no execution gate, and grants no rights. Object Registry persistence remains an integration dependency.

## Handover required before collection and benchmark

1. **Project data owner:** supply at least 50 unique meeting-video source records, stable IDs, provenance/source owner, and an approved transfer/storage location. Confirm which local POC candidates, if any, may be reviewed; none is presumed eligible.
2. **QA/BA/reviewers:** prepare validated transcripts and language labels; diarization segments with overlap observations; OCR frame/keyframe labels; Summary ratings bound to generated-output hashes; and reviewer-verified Action Items. Keep reference provenance with each annotation.
3. **Policy owner:** decide internal benchmark permission, named external-provider permission, training permission, retention/deletion, and output-sharing rights as separate decisions.
4. **QA/BA/Leader:** confirm the definition of a unique meeting/video, metric-specific coverage denominators, language mix, representative duration/quality/speaker/action-item bands, STT normalization review, OCR frame aggregation policy, Summary rubric anchors, and whether overlap cases are excluded from current DER. Set acceptance thresholds only through the project's approved criteria.
5. **Benchmark operator:** after approvals and labels, create a versioned manifest, verify approved media checksums and references, freeze pipeline/model/prompt/config versions and target environment, then run the isolated benchmark and report missing/failed denominators. External-provider runs still require their separate security approval path.

## No new readiness code in this slice

The existing manifest model already rejects duplicate sample IDs, duplicate metric/ground-truth declarations, missing declared ground truth, incompatible metric/input types, malformed checksum syntax, and invalid permission combinations. The loader validates reference path boundaries, sample keys, and checksums when supplied. Metric calculators preserve missing references and expose the DER overlap limitation. Existing runner reports preserve per-metric denominators. This package adds a metadata inventory and a human-readable readiness/coverage report rather than creating a parallel dataset-management or annotation-validation framework.

The inventory is not an approved benchmark manifest. The local media files remain `CANDIDATE_UNVERIFIED`, `GROUND_TRUTH_PENDING`, and `EXCLUDED` until the project supplies the records below.
