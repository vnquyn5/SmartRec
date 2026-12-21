"""Runtime authorization for the repository's single synthetic Local fixture.

This module intentionally does not accept caller-supplied approval booleans.
The only authorized data is pinned by repository path, manifest identity, and
SHA-256 checksums for every input and label artifact.
"""

from __future__ import annotations

import hashlib
import json
import math
from threading import Lock
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Mapping

from app.services.llm_runtime_config import configuration_version_for
from app.schemas.meeting_summary import SCHEMA_VERSION
from benchmarks.evaluation_manifest import DatasetManifest


LOCAL_SYNTHETIC_MODE = "LOCAL_SYNTHETIC"
APPROVED_LOCAL_ENDPOINT = "http://127.0.0.1:11434/api/generate"
SUPPORTED_LOCAL_MODELS = frozenset({
    "qwen2.5:7b-instruct-q4_K_M",
    "qwen2.5:3b-instruct-q4_K_M",
})
MAX_SYNTHETIC_REQUESTS = 2

_FIXTURE_ROOT = Path(__file__).resolve().parents[1] / "tests" / "fixtures" / "evaluation"
_MANIFEST_PATH = _FIXTURE_ROOT / "synthetic_dataset_manifest.json"
_MANIFEST_SHA256 = "7741c73c6f6425d78cd12ca1bfdc94dd329198bff3b849e1a5e67fc2acfd073e"
_ARTIFACT_SHA256 = {
    "synthetic_inputs.json": "d7847d56382b4e08ee587c2af3663f673d540564b8c389ad781716ff25d17d29",
    "synthetic_ground_truth.json": "038c95bec048b2ab293ee3839f921f75b74912ad3c05bff6269422924380f319",
}
_SAMPLE_IDS = ("SYN-LLM-001", "SYN-LLM-002")
_GRANT_SEAL = object()


@dataclass(frozen=True)
class LocalSyntheticExecutionGrant:
    """Runtime-only proof bound to this fixture, configuration, and contexts."""

    dataset_id: str
    dataset_version: str
    manifest_sha256: str
    model_identifier: str
    model_config_version: str
    prompt_identifier: str
    prompt_version: str
    output_schema_version: str
    prompt_release_fingerprint: str
    endpoint: str
    inference_parameters: tuple[tuple[str, float | int], ...]
    timeout_seconds: float
    connect_timeout_seconds: float
    allowed_context_fingerprints: tuple[tuple[str, str], ...]
    _seal: object = field(repr=False, compare=False)
    _used_samples: set[str] = field(default_factory=set, init=False, repr=False, compare=False)
    _usage_lock: Lock = field(default_factory=Lock, init=False, repr=False, compare=False)

    def __post_init__(self) -> None:
        if self._seal is not _GRANT_SEAL:
            raise SyntheticFixtureAuthorizationError("RUNTIME_AUTHORIZATION_INVALID")
        object.__setattr__(self, "allowed_context_fingerprints", tuple(sorted(dict(
            self.allowed_context_fingerprints
        ).items())))

    def __deepcopy__(self, memo: dict[int, Any]) -> "LocalSyntheticExecutionGrant":
        # The grant is immutable; preserving its seal identity across the
        # runner's defensive request copy is part of the authorization check.
        return self

    def consume_sample(self, sample_id: str, context_fingerprint: str) -> bool:
        """Allow at most one provider attempt for each pinned fixture sample."""
        if self._seal is not _GRANT_SEAL:
            return False
        expected = dict(self.allowed_context_fingerprints).get(sample_id)
        if expected is None or expected != context_fingerprint:
            return False
        with self._usage_lock:
            if sample_id in self._used_samples:
                return False
            self._used_samples.add(sample_id)
        return True


class SyntheticFixtureAuthorizationError(RuntimeError):
    """The supplied run is outside the fixed synthetic Local evaluation scope."""


@dataclass(frozen=True)
class VerifiedSyntheticDataset:
    manifest: DatasetManifest
    samples: dict[str, dict[str, Any]]
    manifest_sha256: str
    artifact_sha256: dict[str, str]
    execution_grant: LocalSyntheticExecutionGrant | None = None


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _canonical_fingerprint(value: Any) -> str:
    encoded = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return _sha256(encoded.encode("utf-8"))


def _read_pinned_file(path: Path, expected_sha256: str, label: str) -> bytes:
    if path.is_symlink() or not path.is_file():
        raise SyntheticFixtureAuthorizationError(f"{label}_FILE_INVALID")
    try:
        content = path.read_bytes()
    except OSError as exc:
        raise SyntheticFixtureAuthorizationError(f"{label}_FILE_UNAVAILABLE") from exc
    if _sha256(content) != expected_sha256:
        raise SyntheticFixtureAuthorizationError(f"{label}_CHECKSUM_MISMATCH")
    return content


def _load_verified_dataset(manifest_path: str | Path) -> VerifiedSyntheticDataset:
    candidate = Path(manifest_path)
    if candidate.is_symlink():
        raise SyntheticFixtureAuthorizationError("SYNTHETIC_MANIFEST_SYMLINK_FORBIDDEN")
    try:
        resolved = candidate.resolve(strict=True)
        trusted_manifest = _MANIFEST_PATH.resolve(strict=True)
    except OSError as exc:
        raise SyntheticFixtureAuthorizationError("SYNTHETIC_MANIFEST_UNAVAILABLE") from exc
    if resolved != trusted_manifest:
        raise SyntheticFixtureAuthorizationError("SYNTHETIC_FIXTURE_IDENTITY_UNVERIFIED")

    manifest_bytes = _read_pinned_file(trusted_manifest, _MANIFEST_SHA256, "SYNTHETIC_MANIFEST")
    try:
        manifest = DatasetManifest.model_validate_json(manifest_bytes)
    except Exception as exc:
        raise SyntheticFixtureAuthorizationError("SYNTHETIC_MANIFEST_INVALID") from exc

    if (manifest.dataset_id != "smartrec.synthetic.llm-evaluation"
            or manifest.dataset_version != "synthetic-1"
            or tuple(sample.sample_id for sample in manifest.samples) != _SAMPLE_IDS):
        raise SyntheticFixtureAuthorizationError("SYNTHETIC_FIXTURE_IDENTITY_MISMATCH")

    for sample in manifest.samples:
        expected_input = f"synthetic_inputs.json#{sample.sample_id}"
        expected_truth = f"synthetic_ground_truth.json#{sample.sample_id}"
        if (sample.input_type != "LLM_CONTEXT"
                or sample.input_artifact != expected_input
                or sample.ground_truth_artifact != expected_truth
                or sample.source_provenance != "SYNTHETIC_TEST_FIXTURE"
                or sample.data_usage_permission != "SYNTHETIC_FIXTURE"
                or sample.external_provider_approved
                or sample.annotation_status != "SYNTHETIC_EXPECTED"):
            raise SyntheticFixtureAuthorizationError("SYNTHETIC_SAMPLE_CONTRACT_MISMATCH")

    verified_artifacts: dict[str, bytes] = {}
    artifact_hashes: dict[str, str] = {}
    for filename, expected_hash in _ARTIFACT_SHA256.items():
        content = _read_pinned_file(_FIXTURE_ROOT / filename, expected_hash, filename.upper())
        verified_artifacts[filename] = content
        artifact_hashes[filename] = expected_hash

    try:
        documents = {
            filename: json.loads(content)
            for filename, content in verified_artifacts.items()
        }
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise SyntheticFixtureAuthorizationError("SYNTHETIC_ARTIFACT_INVALID") from exc

    loaded: dict[str, dict[str, Any]] = {}
    for sample in manifest.samples:
        input_data = documents["synthetic_inputs.json"].get("samples", {}).get(sample.sample_id)
        ground_truth = documents["synthetic_ground_truth.json"].get("samples", {}).get(sample.sample_id)
        if not isinstance(input_data, dict) or not isinstance(ground_truth, dict):
            raise SyntheticFixtureAuthorizationError("SYNTHETIC_SAMPLE_CONTENT_INVALID")
        loaded[sample.sample_id] = {"input": input_data, "ground_truth": ground_truth}

    return VerifiedSyntheticDataset(
        manifest=manifest,
        samples=loaded,
        manifest_sha256=_MANIFEST_SHA256,
        artifact_sha256=artifact_hashes,
    )


def authorize_local_synthetic_execution(
    manifest_path: str | Path,
    *,
    execution_mode: str,
    model_identifier: str,
    model_config_version: str,
    prompt_identifier: str,
    prompt_version: str,
    output_schema_version: str,
    prompt_release_fingerprint: str,
    endpoint: str,
    inference_parameters: Mapping[str, Any],
    request_bound: int,
    timeout_seconds: float,
    connect_timeout_seconds: float,
    output_dir: str | Path,
) -> VerifiedSyntheticDataset:
    """Authorize only an explicit, bounded Local run over the pinned fixture."""
    if execution_mode != LOCAL_SYNTHETIC_MODE:
        raise SyntheticFixtureAuthorizationError("EXPLICIT_LOCAL_SYNTHETIC_MODE_REQUIRED")
    if model_identifier not in SUPPORTED_LOCAL_MODELS:
        raise SyntheticFixtureAuthorizationError("LOCAL_MODEL_NOT_APPROVED_FOR_EVALUATION")
    if model_config_version != configuration_version_for(model_identifier):
        raise SyntheticFixtureAuthorizationError("LOCAL_MODEL_CONFIG_VERSION_MISMATCH")
    if (prompt_identifier != "meeting-summary"
            or not isinstance(prompt_version, str) or not prompt_version.strip()
            or output_schema_version != SCHEMA_VERSION
            or not isinstance(prompt_release_fingerprint, str)
            or not prompt_release_fingerprint.strip()):
        raise SyntheticFixtureAuthorizationError("FROZEN_PROMPT_CONFIGURATION_REQUIRED")
    if endpoint != APPROVED_LOCAL_ENDPOINT:
        raise SyntheticFixtureAuthorizationError("LOCAL_ENDPOINT_NOT_APPROVED")
    if not isinstance(inference_parameters, Mapping):
        raise SyntheticFixtureAuthorizationError("LOCAL_INFERENCE_CONFIGURATION_INVALID")
    parameters = dict(inference_parameters)
    temperature = parameters.get("temperature")
    max_tokens = parameters.get("max_tokens")
    if (set(parameters) != {"temperature", "max_tokens"}
            or isinstance(temperature, bool) or not isinstance(temperature, (int, float))
            or not math.isfinite(temperature) or not 0 <= temperature <= 2
            or type(max_tokens) is not int or not 1 <= max_tokens <= 8192):
        raise SyntheticFixtureAuthorizationError("LOCAL_INFERENCE_CONFIGURATION_INVALID")
    if type(request_bound) is not int or not 1 <= request_bound <= MAX_SYNTHETIC_REQUESTS:
        raise SyntheticFixtureAuthorizationError("LOCAL_REQUEST_BOUND_INVALID")
    if (isinstance(timeout_seconds, bool) or not isinstance(timeout_seconds, (int, float))
            or not 0 < timeout_seconds <= 180):
        raise SyntheticFixtureAuthorizationError("LOCAL_TIMEOUT_INVALID")
    if (isinstance(connect_timeout_seconds, bool)
            or not isinstance(connect_timeout_seconds, (int, float))
            or not 0 < connect_timeout_seconds <= 10):
        raise SyntheticFixtureAuthorizationError("LOCAL_CONNECT_TIMEOUT_INVALID")
    destination = Path(output_dir)
    if not destination.is_absolute():
        raise SyntheticFixtureAuthorizationError("ABSOLUTE_OUTPUT_DIRECTORY_REQUIRED")
    resolved_destination = destination.resolve(strict=False)
    resolved_fixture_root = _FIXTURE_ROOT.resolve(strict=True)
    if (resolved_destination == resolved_fixture_root
            or resolved_fixture_root in resolved_destination.parents):
        raise SyntheticFixtureAuthorizationError("REPORT_OUTPUT_CANNOT_BE_FIXTURE_DIRECTORY")

    verified = _load_verified_dataset(manifest_path)
    if len(verified.manifest.samples) > request_bound:
        raise SyntheticFixtureAuthorizationError("REQUEST_BOUND_BELOW_FIXTURE_SIZE")
    allowed_contexts = {
        sample.sample_id: _canonical_fingerprint({
            "input_type": sample.input_type,
            "input_data": verified.samples[sample.sample_id]["input"],
        })
        for sample in verified.manifest.samples
    }
    grant = LocalSyntheticExecutionGrant(
        dataset_id=verified.manifest.dataset_id,
        dataset_version=verified.manifest.dataset_version,
        manifest_sha256=verified.manifest_sha256,
        model_identifier=model_identifier,
        model_config_version=model_config_version,
        prompt_identifier=prompt_identifier,
        prompt_version=prompt_version,
        output_schema_version=output_schema_version,
        prompt_release_fingerprint=prompt_release_fingerprint,
        endpoint=endpoint,
        inference_parameters=tuple(sorted(parameters.items())),
        timeout_seconds=float(timeout_seconds),
        connect_timeout_seconds=float(connect_timeout_seconds),
        allowed_context_fingerprints=tuple(allowed_contexts.items()),
        _seal=_GRANT_SEAL,
    )
    return VerifiedSyntheticDataset(
        manifest=verified.manifest,
        samples=verified.samples,
        manifest_sha256=verified.manifest_sha256,
        artifact_sha256=verified.artifact_sha256,
        execution_grant=grant,
    )


def validates_local_synthetic_grant(
    grant: object,
    *,
    sample_id: str,
    input_type: str,
    input_data: Mapping[str, Any],
    context_fingerprint: str,
    model_identifier: str,
    model_config_version: str,
    prompt_identifier: str,
    prompt_version: str,
    output_schema_version: str,
    prompt_release_fingerprint: str,
    endpoint: str,
    inference_parameters: Mapping[str, Any],
    timeout_seconds: float,
    connect_timeout_seconds: float,
) -> bool:
    """Check the sealed runtime grant before request data reaches LocalLLMClient."""
    if not isinstance(grant, LocalSyntheticExecutionGrant):
        return False
    expected_context = dict(grant.allowed_context_fingerprints).get(sample_id)
    if expected_context is None or expected_context != context_fingerprint:
        return False
    if not isinstance(input_data, Mapping):
        return False
    source_input = dict(input_data)
    source_input.pop("prompt", None)
    actual_context = _canonical_fingerprint({
        "input_type": input_type,
        "input_data": source_input,
    })
    parameters = tuple(sorted(dict(inference_parameters).items()))
    return (
        grant._seal is _GRANT_SEAL
        and grant.dataset_id == "smartrec.synthetic.llm-evaluation"
        and grant.dataset_version == "synthetic-1"
        and grant.manifest_sha256 == _MANIFEST_SHA256
        and expected_context == actual_context
        and grant.model_identifier == model_identifier
        and grant.model_config_version == model_config_version
        and grant.prompt_identifier == prompt_identifier
        and grant.prompt_version == prompt_version
        and grant.output_schema_version == output_schema_version
        and grant.prompt_release_fingerprint == prompt_release_fingerprint
        and grant.endpoint == endpoint == APPROVED_LOCAL_ENDPOINT
        and grant.inference_parameters == parameters
        and grant.timeout_seconds == timeout_seconds
        and grant.connect_timeout_seconds == connect_timeout_seconds
    )


def consume_local_synthetic_sample(
    grant: object,
    *,
    sample_id: str,
    context_fingerprint: str,
) -> bool:
    """Consume one approved sample attempt without accepting boolean grants."""
    return (
        isinstance(grant, LocalSyntheticExecutionGrant)
        and grant.consume_sample(sample_id, context_fingerprint)
    )
