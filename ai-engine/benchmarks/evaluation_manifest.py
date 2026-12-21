"""Strict, file-backed manifests for offline SmartRec evaluations."""

from __future__ import annotations

import hashlib
import json
import re
from pathlib import Path
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, StrictBool, StrictInt, StrictStr, model_validator


InputType = Literal["LLM_CONTEXT", "AUDIO_MEDIA", "VIDEO_MEDIA", "OCR_TEXT"]
GroundTruthKind = Literal[
    "TRANSCRIPT", "SPEAKER_ANNOTATIONS", "OCR_TEXT", "SUMMARY_RUBRIC", "ACTION_ITEMS"
]
MetricName = Literal[
    "WER", "CER", "DER", "OCR_CER", "OCR_EXACT_MATCH", "SUMMARY_RUBRIC",
    "ACTION_ITEM_PRF", "ASSIGNEE_ACCURACY", "DEADLINE_ACCURACY",
    "JSON_VALIDITY", "SCHEMA_VALIDITY", "EVIDENCE_REF_VALIDITY", "LATENCY", "TOKENS",
]
AnnotationStatus = Literal[
    "NONE", "PARTIAL", "HUMAN_REVIEWED", "VALIDATED_GROUND_TRUTH", "SYNTHETIC_EXPECTED"
]
UsagePermission = Literal[
    "SYNTHETIC_FIXTURE", "APPROVED_INTERNAL", "NOT_APPROVED", "UNKNOWN"
]

_CHECKSUM = re.compile(r"sha256:[0-9a-f]{64}\Z")
_METRIC_GROUND_TRUTH: dict[str, set[str]] = {
    "WER": {"TRANSCRIPT"},
    "CER": {"TRANSCRIPT"},
    "DER": {"SPEAKER_ANNOTATIONS"},
    "OCR_CER": {"OCR_TEXT"},
    "OCR_EXACT_MATCH": {"OCR_TEXT"},
    "SUMMARY_RUBRIC": {"SUMMARY_RUBRIC"},
    "ACTION_ITEM_PRF": {"ACTION_ITEMS"},
    "ASSIGNEE_ACCURACY": {"ACTION_ITEMS"},
    "DEADLINE_ACCURACY": {"ACTION_ITEMS"},
}
_METRIC_INPUTS: dict[str, set[str]] = {
    "WER": {"AUDIO_MEDIA", "VIDEO_MEDIA"},
    "CER": {"AUDIO_MEDIA", "VIDEO_MEDIA"},
    "DER": {"AUDIO_MEDIA", "VIDEO_MEDIA"},
    "OCR_CER": {"VIDEO_MEDIA", "OCR_TEXT"},
    "OCR_EXACT_MATCH": {"VIDEO_MEDIA", "OCR_TEXT"},
    "SUMMARY_RUBRIC": {"LLM_CONTEXT"},
    "ACTION_ITEM_PRF": {"LLM_CONTEXT"},
    "ASSIGNEE_ACCURACY": {"LLM_CONTEXT"},
    "DEADLINE_ACCURACY": {"LLM_CONTEXT"},
    "JSON_VALIDITY": {"LLM_CONTEXT"},
    "SCHEMA_VALIDITY": {"LLM_CONTEXT"},
    "EVIDENCE_REF_VALIDITY": {"LLM_CONTEXT"},
    "LATENCY": {"LLM_CONTEXT", "AUDIO_MEDIA", "VIDEO_MEDIA", "OCR_TEXT"},
    "TOKENS": {"LLM_CONTEXT"},
}


class ManifestModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class DatasetSample(ManifestModel):
    sample_id: StrictStr = Field(min_length=1, max_length=120)
    input_type: InputType
    input_artifact: StrictStr = Field(min_length=1)
    ground_truth_artifact: StrictStr | None = None
    source_provenance: StrictStr = Field(min_length=1)
    language: StrictStr | None = None
    duration_ms: StrictInt | None = Field(default=None, ge=0)
    annotation_status: AnnotationStatus = "NONE"
    ground_truth_kinds: list[GroundTruthKind] = Field(default_factory=list)
    data_usage_permission: UsagePermission = "UNKNOWN"
    external_provider_approved: StrictBool = False
    artifact_checksum: StrictStr | None = None
    metrics: list[MetricName] = Field(default_factory=list)

    @model_validator(mode="after")
    def validate_contract(self):
        if len(self.ground_truth_kinds) != len(set(self.ground_truth_kinds)):
            raise ValueError("ground_truth_kinds contains duplicates")
        if len(self.metrics) != len(set(self.metrics)):
            raise ValueError("metrics contains duplicates")
        if self.ground_truth_kinds and not self.ground_truth_artifact:
            raise ValueError("ground_truth_artifact is required when annotations are listed")
        if not self.ground_truth_kinds and self.ground_truth_artifact:
            raise ValueError("ground_truth_artifact requires declared ground_truth_kinds")
        if self.annotation_status == "NONE" and self.ground_truth_kinds:
            raise ValueError("annotation_status NONE conflicts with declared ground truth")
        if self.annotation_status == "SYNTHETIC_EXPECTED" and self.data_usage_permission != "SYNTHETIC_FIXTURE":
            raise ValueError("synthetic expected labels require SYNTHETIC_FIXTURE permission")
        if self.external_provider_approved and self.data_usage_permission != "APPROVED_INTERNAL":
            raise ValueError("external provider approval requires explicitly approved internal data")
        if self.artifact_checksum is not None and not _CHECKSUM.fullmatch(self.artifact_checksum):
            raise ValueError("artifact_checksum must be sha256:<64 lowercase hex characters>")
        for metric in self.metrics:
            if self.input_type not in _METRIC_INPUTS[metric]:
                raise ValueError(f"metric {metric} is incompatible with input_type {self.input_type}")
            needed = _METRIC_GROUND_TRUTH.get(metric, set())
            if not needed.issubset(set(self.ground_truth_kinds)):
                raise ValueError(f"metric {metric} requires ground truth kinds {sorted(needed)}")
            if needed and self.annotation_status not in {"VALIDATED_GROUND_TRUTH", "SYNTHETIC_EXPECTED"}:
                raise ValueError(f"metric {metric} requires validated ground truth or synthetic expected labels")
        return self


class DatasetManifest(ManifestModel):
    manifest_schema: Literal["smartrec.evaluation.dataset.v1"]
    dataset_id: StrictStr = Field(min_length=1, max_length=160)
    dataset_version: StrictStr = Field(min_length=1, max_length=80)
    description: StrictStr = Field(min_length=1, max_length=500)
    samples: list[DatasetSample] = Field(min_length=1)

    @model_validator(mode="after")
    def validate_unique_samples(self):
        identifiers = [sample.sample_id for sample in self.samples]
        if len(identifiers) != len(set(identifiers)):
            raise ValueError("sample_id values must be unique")
        return self


def _resolve_artifact_reference(root: Path, reference: str) -> tuple[Path, str]:
    """Resolve path#key references under root, rejecting traversal and symlinks."""
    relative_text, separator, key = reference.partition("#")
    if not separator or not relative_text or not key:
        raise ValueError("artifact references must use relative/path.json#sample_id")
    relative = Path(relative_text)
    if relative.is_absolute() or ".." in relative.parts:
        raise ValueError("artifact reference must stay inside the dataset directory")
    root = root.resolve(strict=True)
    current = root
    for part in relative.parts:
        current = current / part
        if current.is_symlink():
            raise ValueError("artifact reference symlinks are not allowed")
    path = current.resolve(strict=True)
    if root not in path.parents or not path.is_file():
        raise ValueError("artifact reference must point to a file inside the dataset directory")
    return path, key


def load_dataset_manifest(path: str | Path) -> tuple[DatasetManifest, dict[str, dict[str, Any]]]:
    """Load a manifest and its referenced JSON inputs/labels without network I/O."""
    manifest_path = Path(path).resolve(strict=True)
    manifest = DatasetManifest.model_validate_json(manifest_path.read_text(encoding="utf-8"))
    root = manifest_path.parent
    loaded_files: dict[Path, dict[str, Any]] = {}

    def read_reference(reference: str) -> Any:
        artifact_path, key = _resolve_artifact_reference(root, reference)
        if artifact_path not in loaded_files:
            loaded_files[artifact_path] = json.loads(artifact_path.read_text(encoding="utf-8"))
        document = loaded_files[artifact_path]
        samples = document.get("samples") if isinstance(document, dict) else None
        if not isinstance(samples, dict) or key not in samples:
            raise ValueError(f"artifact reference key not found: {key}")
        return samples[key]

    result: dict[str, dict[str, Any]] = {}
    for sample in manifest.samples:
        input_key = sample.input_artifact.partition("#")[2]
        if input_key != sample.sample_id:
            raise ValueError(f"input artifact key must match sample_id: {sample.sample_id}")
        input_data = read_reference(sample.input_artifact)
        if not isinstance(input_data, dict):
            raise ValueError(f"input for {sample.sample_id} must be a JSON object")
        if sample.artifact_checksum:
            artifact_path, _ = _resolve_artifact_reference(root, sample.input_artifact)
            digest = hashlib.sha256(artifact_path.read_bytes()).hexdigest()
            if sample.artifact_checksum != f"sha256:{digest}":
                raise ValueError(f"artifact checksum mismatch for {sample.sample_id}")
        if sample.ground_truth_artifact and sample.ground_truth_artifact.partition("#")[2] != sample.sample_id:
            raise ValueError(f"ground-truth artifact key must match sample_id: {sample.sample_id}")
        ground_truth = read_reference(sample.ground_truth_artifact) if sample.ground_truth_artifact else None
        if ground_truth is not None and not isinstance(ground_truth, dict):
            raise ValueError(f"ground truth for {sample.sample_id} must be a JSON object")
        result[sample.sample_id] = {"input": input_data, "ground_truth": ground_truth}
    return manifest, result
