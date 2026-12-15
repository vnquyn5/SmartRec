"""Validated ingestion contract for isolated full-pipeline result artifacts.

This module validates exported result JSON only. It does not start workers,
fetch media, call production APIs, or persist benchmark results.
"""

from __future__ import annotations

import hashlib
import json
import re
from pathlib import Path
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, StrictInt, StrictStr, model_validator

from benchmarks.evaluation_manifest import DatasetManifest, load_dataset_manifest


class ResultModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


StageName = Literal[
    "MEDIA_PREPROCESSING", "ASR", "DIARIZATION", "OCR",
    "CONTEXT_PREPARATION", "LLM", "STRUCTURED_VALIDATION", "ARTIFACT_PUBLICATION",
]
Outcome = Literal[
    "SUCCESS", "FAILED", "SKIPPED", "BLOCKED", "INVALID_INPUT", "CANCELLED", "TIMEOUT", "UNKNOWN"
]


class StageResult(ResultModel):
    stage: StageName
    outcome: Outcome
    duration_ms: StrictInt | None = Field(default=None, ge=0)
    failure_code: StrictStr | None = None
    skip_reason: StrictStr | None = None

    @model_validator(mode="after")
    def validate_outcome_metadata(self):
        if self.outcome in {"FAILED", "BLOCKED", "INVALID_INPUT", "CANCELLED", "TIMEOUT", "UNKNOWN"} \
                and not self.failure_code:
            raise ValueError("non-successful stages require failure_code")
        if self.outcome == "SKIPPED" and not self.skip_reason:
            raise ValueError("skipped stages require skip_reason")
        if self.outcome == "SUCCESS" and (self.failure_code is not None or self.skip_reason is not None):
            raise ValueError("successful stages cannot carry failure or skip metadata")
        return self


class BackendStageEvidence(ResultModel):
    """Persisted queue-worker stage state; separate from the finer AI evaluation stages."""
    stage: Literal["FFMPEG", "WEBRTC", "PYANNOTE", "OUTPUT"]
    status: Literal["PENDING", "PROCESSING", "RETRYING", "PAUSED", "CANCELLED", "SUCCESS", "FAILED", "SKIPPED"]
    retry_count: StrictInt | None = Field(default=None, ge=0)
    error_code: StrictStr | None = Field(default=None, pattern=r"^[A-Z0-9_]{1,80}$")
    started_at: StrictStr | None = Field(default=None, max_length=64)
    completed_at: StrictStr | None = Field(default=None, max_length=64)


class JobConfigurationEvidence(ResultModel):
    prompt_version: StrictStr | None = Field(default=None, max_length=120)
    model_config_version: StrictStr | None = Field(default=None, max_length=100)
    model_identifier: StrictStr | None = Field(default=None, max_length=255)


class ProviderOutcomeEvidence(ResultModel):
    task_type: StrictStr | None = Field(default=None, max_length=100)
    provider: Literal["LOCAL", "GEMINI"] | None = None
    model_name: StrictStr | None = Field(default=None, max_length=255)
    model_version: StrictStr | None = Field(default=None, max_length=100)
    prompt_version: StrictStr | None = Field(default=None, max_length=120)
    model_config_version: StrictStr | None = Field(default=None, max_length=100)
    status: Literal["success", "failed"] | None = None
    error_code: StrictStr | None = Field(default=None, pattern=r"^[A-Z0-9_]{1,80}$")
    fallback_used: bool | None = None


class PersistedResultInventory(ResultModel):
    summary_present: bool
    transcript_count: StrictInt = Field(ge=0)
    action_item_count: StrictInt = Field(ge=0)


class ArtifactReference(ResultModel):
    artifact_id: StrictStr = Field(min_length=1, max_length=200)
    sha256: StrictStr = Field(pattern=r"sha256:[0-9a-f]{64}")
    artifact_kind: Literal["SUMMARY", "TRANSCRIPT", "OCR", "ACTION_ITEMS", "OTHER"]


class PipelineSampleResult(ResultModel):
    sample_id: StrictStr = Field(min_length=1, max_length=120)
    input_fingerprint: StrictStr = Field(pattern=r"sha256:[0-9a-f]{64}")
    outcome: Outcome
    overall_duration_ms: StrictInt | None = Field(default=None, ge=0)
    pipeline_version: StrictStr | None = Field(default=None, max_length=120)
    stages: list[StageResult] = Field(min_length=1)
    artifacts: list[ArtifactReference] = Field(default_factory=list)
    failure_code: StrictStr | None = None
    skip_reason: StrictStr | None = None
    meeting_id: StrictStr | None = None
    media_file_id: StrictStr | None = None
    job_id: StrictStr | None = None
    observed_job_status: StrictStr | None = None
    result_components: list[StrictStr] = Field(default_factory=list)
    llm_status: StrictStr | None = None
    llm_provider: StrictStr | None = None
    persisted_result_inventory: PersistedResultInventory | None = None
    job_configuration: JobConfigurationEvidence | None = None
    backend_stage_outcomes: list[BackendStageEvidence] = Field(default_factory=list)
    provider_outcomes: list[ProviderOutcomeEvidence] = Field(default_factory=list)

    @model_validator(mode="after")
    def validate_sample(self):
        names = [stage.stage for stage in self.stages]
        if len(names) != len(set(names)):
            raise ValueError("stage names must be unique per sample")
        if self.outcome == "SUCCESS" and any(stage.outcome != "SUCCESS" for stage in self.stages):
            raise ValueError("successful samples require successful outcomes for every recorded stage")
        if self.outcome in {"FAILED", "BLOCKED", "INVALID_INPUT", "CANCELLED", "TIMEOUT", "UNKNOWN"} \
                and not self.failure_code:
            raise ValueError("non-successful sample outcome requires failure_code")
        if self.outcome == "SKIPPED" and not self.skip_reason:
            raise ValueError("skipped samples require skip_reason")
        return self


class CreatedResource(ResultModel):
    sample_id: StrictStr = Field(min_length=1, max_length=120)
    resource_type: Literal["PENDING_UPLOAD", "OBJECT", "MEDIA_FILE", "MEETING", "JOB"]
    resource_id: StrictStr | None = Field(default=None, max_length=512)
    state: Literal["CREATED", "CONFIRMED", "OUTCOME_UNKNOWN"]
    cleanup_action: Literal["MANUAL_REVIEW_REQUIRED"] = "MANUAL_REVIEW_REQUIRED"


class FullPipelineResultArtifact(ResultModel):
    result_schema: Literal["smartrec.evaluation.full-pipeline-result.v1"]
    run_id: StrictStr = Field(min_length=1, max_length=160)
    dataset_id: StrictStr = Field(min_length=1, max_length=160)
    dataset_version: StrictStr = Field(min_length=1, max_length=80)
    execution_mode: Literal["MOCK_FIXTURE", "REAL"]
    runtime_environment: Literal["TEST_FIXTURE", "STAGING_ISOLATED"]
    provider: Literal["LOCAL", "GEMINI", "UNKNOWN"]
    model_identifier: StrictStr | None = Field(default=None, max_length=120)
    model_version: StrictStr | None = None
    model_weight_sha256: StrictStr | None = Field(default=None, pattern=r"sha256:[0-9a-f]{64}")
    model_config_version: StrictStr | None = Field(default=None, max_length=120)
    provenance_status: Literal["VERIFIED", "PARTIAL", "UNAVAILABLE"] = "PARTIAL"
    source_revision: StrictStr
    source_tree_clean: bool | None = None
    pipeline_version: StrictStr | None = Field(default=None, max_length=120)
    model_config_fingerprint: StrictStr | None = Field(default=None, pattern=r"sha256:[0-9a-f]{64}")
    prompt_identifier: StrictStr | None = Field(default=None, max_length=120)
    prompt_version: StrictStr | None = Field(default=None, max_length=120)
    prompt_release_fingerprint: StrictStr | None = Field(default=None, pattern=r"sha256:[0-9a-f]{64}")
    schema_version: StrictStr | None = Field(default=None, max_length=120)
    results: list[PipelineSampleResult] = Field(min_length=1)
    created_resources: list[CreatedResource] = Field(default_factory=list)

    @model_validator(mode="after")
    def validate_run(self):
        if self.execution_mode == "MOCK_FIXTURE" and self.runtime_environment != "TEST_FIXTURE":
            raise ValueError("mock fixture results must declare TEST_FIXTURE environment")
        if self.execution_mode == "REAL" and self.runtime_environment != "STAGING_ISOLATED":
            raise ValueError("real full-pipeline artifacts must declare STAGING_ISOLATED")
        if not re.fullmatch(r"[0-9a-f]{40,64}", self.source_revision):
            raise ValueError("source_revision must be a full git revision")
        if self.provenance_status == "VERIFIED" and not all((
            self.model_identifier,
            self.model_config_version,
            self.pipeline_version,
            self.model_config_fingerprint,
            self.prompt_identifier,
            self.prompt_version,
            self.prompt_release_fingerprint,
            self.schema_version,
        )):
            raise ValueError("verified provenance requires explicit pinned model, prompt, schema and pipeline fields")
        ids = [item.sample_id for item in self.results]
        if len(ids) != len(set(ids)):
            raise ValueError("result sample_id values must be unique")
        return self


def _fingerprint(value: object) -> str:
    encoded = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return "sha256:" + hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def _verify_media_checksum(root: Path, input_data: dict, permission: str, execution_mode: str) -> None:
    reference = input_data.get("media_artifact")
    expected = input_data.get("media_sha256")
    if (not isinstance(reference, str) or not reference
            or not isinstance(expected, str)
            or not re.fullmatch(r"sha256:[0-9a-f]{64}", expected)):
        raise ValueError("media artifact path and sha256 checksum are required")
    if permission not in {"APPROVED_INTERNAL", "SYNTHETIC_FIXTURE"}:
        raise ValueError("media usage is not approved for result validation")
    if execution_mode == "REAL" and permission != "APPROVED_INTERNAL":
        raise ValueError("real full-pipeline results require APPROVED_INTERNAL media")
    relative = Path(reference)
    if relative.is_absolute() or ".." in relative.parts:
        raise ValueError("media artifact reference must stay inside the dataset directory")
    root = root.resolve(strict=True)
    current = root
    for part in relative.parts:
        current = current / part
        if current.is_symlink():
            raise ValueError("media artifact symlinks are not allowed")
    media_path = current.resolve(strict=True)
    if root not in media_path.parents or not media_path.is_file():
        raise ValueError("media artifact must be a file inside the dataset directory")
    digest = hashlib.sha256()
    with media_path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    if expected != f"sha256:{digest.hexdigest()}":
        raise ValueError("media artifact checksum mismatch")


def ingest_full_pipeline_results(
    manifest_path: str | Path,
    result_path: str | Path,
) -> FullPipelineResultArtifact:
    """Validate a result artifact against a local versioned manifest.

    Exact sample coverage is required so failed and blocked samples cannot be
    silently dropped. The returned mode remains MOCK_FIXTURE or REAL as given.
    """
    manifest_file = Path(manifest_path).resolve(strict=True)
    manifest = DatasetManifest.model_validate_json(manifest_file.read_text(encoding="utf-8"))
    artifact = FullPipelineResultArtifact.model_validate_json(
        Path(result_path).read_text(encoding="utf-8")
    )
    if artifact.execution_mode == "REAL":
        raise ValueError("real result ingestion requires a trusted approval/provenance verifier")
    if any(sample.data_usage_permission != "SYNTHETIC_FIXTURE" for sample in manifest.samples):
        raise ValueError("fixture ingestion only reads SYNTHETIC_FIXTURE artifacts")
    manifest, loaded = load_dataset_manifest(manifest_file)
    if (artifact.dataset_id, artifact.dataset_version) != (manifest.dataset_id, manifest.dataset_version):
        raise ValueError("result artifact dataset identity does not match manifest")
    expected = {sample.sample_id: sample for sample in manifest.samples}
    received = {item.sample_id: item for item in artifact.results}
    if set(received) != set(expected):
        raise ValueError("result artifact must retain every manifest sample exactly once")

    for sample_id, result in received.items():
        sample = expected[sample_id]
        if sample.input_type not in {"AUDIO_MEDIA", "VIDEO_MEDIA"}:
            raise ValueError("full-pipeline results require media input samples")
        input_data = loaded[sample_id]["input"]
        if not isinstance(input_data, dict):
            raise ValueError(f"media input must be an object for {sample_id}")
        _verify_media_checksum(
            Path(manifest_path).resolve(strict=True).parent,
            input_data,
            sample.data_usage_permission,
            artifact.execution_mode,
        )
        if artifact.provider == "GEMINI" and not sample.external_provider_approved:
            raise ValueError("Gemini result ingestion requires declared external-provider approval")
        input_fingerprint = _fingerprint(input_data)
        if result.input_fingerprint != input_fingerprint:
            raise ValueError(f"input fingerprint mismatch for {sample_id}")
        required_stages = {
            "MEDIA_PREPROCESSING", "ASR", "DIARIZATION", "CONTEXT_PREPARATION",
            "LLM", "STRUCTURED_VALIDATION", "ARTIFACT_PUBLICATION",
        }
        if sample.input_type == "VIDEO_MEDIA":
            required_stages.add("OCR")
        if not required_stages.issubset({stage.stage for stage in result.stages}):
            raise ValueError(f"required pipeline stage outcomes are missing for {sample_id}")
        if (artifact.pipeline_version is not None
                and result.pipeline_version != artifact.pipeline_version):
            raise ValueError(f"pipeline version mismatch for {sample_id}")
    return artifact
