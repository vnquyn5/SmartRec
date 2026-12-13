"""Non-executing gates for a future isolated real evaluation entry point."""

from __future__ import annotations

from dataclasses import asdict, dataclass
import ipaddress
from pathlib import Path
from typing import Any, Mapping
from urllib.parse import urlsplit

from benchmarks.evaluation_manifest import DatasetManifest
from app.services.llm_runtime_config import configuration_version_for

_LOCAL_MODELS = {
    "qwen2.5:7b-instruct-q4_K_M",
    "qwen2.5:3b-instruct-q4_K_M",
}


@dataclass(frozen=True)
class RealExecutionPreflight:
    status: str
    provider: str
    checked_sample_count: int
    blockers: tuple[str, ...]
    checks: Mapping[str, str]

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def check_real_execution_preflight(
    manifest_path: str | Path,
    *,
    execution_mode: str,
    provider: str,
    model_identifier: str,
    model_config_version: str,
    prompt_identifier: str,
    prompt_version: str,
    prompt_release_fingerprint: str,
    endpoint: str,
    max_requests: int,
    timeout_seconds: float,
    output_dir: str | Path,
) -> RealExecutionPreflight:
    """Validate declared setup without invoking a provider or writing reports.

    No trusted approval verifier exists in this repository. The result therefore
    remains BLOCKED even when every syntactic/configuration check passes.
    """
    blockers: list[str] = []
    checks: dict[str, str] = {}
    count = 0
    try:
        manifest_file = Path(manifest_path).resolve(strict=True)
        manifest = DatasetManifest.model_validate_json(manifest_file.read_text(encoding="utf-8"))
        count = len(manifest.samples)
        checks["dataset_manifest"] = "PASS"
    except Exception:
        manifest = None
        blockers.append("DATASET_MANIFEST_INVALID")
        checks["dataset_manifest"] = "FAIL"

    if execution_mode == "REAL":
        checks["explicit_execution_mode"] = "PASS"
    else:
        blockers.append("EXPLICIT_REAL_MODE_REQUIRED")
        checks["explicit_execution_mode"] = "FAIL"

    if provider not in {"LOCAL", "GEMINI"}:
        blockers.append("EXPLICIT_PROVIDER_INVALID")
        checks["provider"] = "FAIL"
    else:
        checks["provider"] = "PASS"

    pinned = all(isinstance(value, str) and value.strip() for value in (
        model_identifier, model_config_version, prompt_identifier, prompt_version,
        prompt_release_fingerprint,
    ))
    if provider == "LOCAL":
        pinned = pinned and model_identifier in _LOCAL_MODELS
        if pinned:
            pinned = model_config_version == configuration_version_for(model_identifier)
    checks["pinned_model_prompt"] = "PASS" if pinned else "FAIL"
    if not pinned:
        blockers.append("PINNED_MODEL_AND_PROMPT_REQUIRED")

    try:
        parsed_endpoint = urlsplit(endpoint) if isinstance(endpoint, str) else None
    except ValueError:
        parsed_endpoint = None
    endpoint_valid = bool(
        parsed_endpoint
        and parsed_endpoint.scheme in {"http", "https"}
        and parsed_endpoint.hostname
        and parsed_endpoint.username is None
        and parsed_endpoint.password is None
        and parsed_endpoint.query == ""
        and parsed_endpoint.fragment == ""
    )
    if endpoint_valid and provider == "LOCAL":
        host = parsed_endpoint.hostname
        loopback = host == "localhost"
        try:
            loopback = loopback or ipaddress.ip_address(host).is_loopback
        except ValueError:
            pass
        endpoint_valid = loopback and parsed_endpoint.path == "/api/generate"
    checks["target_endpoint_syntax"] = "PASS" if endpoint_valid else "FAIL"
    if not endpoint_valid:
        blockers.append("TARGET_ENDPOINT_INVALID")

    request_bound_valid = type(max_requests) is int and 1 <= max_requests <= 50
    checks["request_bound"] = "PASS" if request_bound_valid else "FAIL"
    if not request_bound_valid:
        blockers.append("REQUEST_COUNT_OUT_OF_BOUNDS")
    timeout_valid = (isinstance(timeout_seconds, (int, float))
                     and not isinstance(timeout_seconds, bool)
                     and 0 < timeout_seconds <= 180)
    checks["timeout_bound"] = "PASS" if timeout_valid else "FAIL"
    if not timeout_valid:
        blockers.append("TIMEOUT_OUT_OF_BOUNDS")
    output_valid = isinstance(output_dir, (str, Path)) and bool(str(output_dir).strip()) and Path(output_dir).is_absolute()
    checks["explicit_output_directory"] = "PASS" if output_valid else "FAIL"
    if not output_valid:
        blockers.append("ABSOLUTE_OUTPUT_DIRECTORY_REQUIRED")

    if manifest is not None:
        # The manifest itself is safe metadata. Do not read referenced sample
        # artifacts until a trusted data approval contract is available.
        blockers.append("DATASET_ARTIFACT_VALIDATION_REQUIRES_APPROVAL")
        checks["dataset_artifacts"] = "BLOCKED"
        if type(max_requests) is not int or count > max_requests:
            blockers.append("REQUEST_BOUND_BELOW_DATASET_SIZE")
            checks["request_count_covers_dataset"] = "FAIL"
        else:
            checks["request_count_covers_dataset"] = "PASS"
        local_approved = all(sample.data_usage_permission == "APPROVED_INTERNAL" for sample in manifest.samples)
        checks["declared_data_usage"] = "PASS" if local_approved else "FAIL"
        if not local_approved:
            blockers.append("APPROVED_INTERNAL_DATA_REQUIRED")
        if provider == "GEMINI":
            external_approved = all(
                sample.data_usage_permission == "APPROVED_INTERNAL" and sample.external_provider_approved
                for sample in manifest.samples
            )
            checks["declared_external_provider_approval"] = "PASS" if external_approved else "FAIL"
            if not external_approved:
                blockers.append("EXTERNAL_PROVIDER_APPROVAL_REQUIRED")
    else:
        checks["request_count_covers_dataset"] = "NOT_RUN"
        checks["declared_data_usage"] = "NOT_RUN"
        checks["dataset_artifacts"] = "NOT_RUN"

    # A manifest field or a caller-supplied boolean is not independent approval.
    # Keep this fail-closed until a project-owned approval contract is integrated.
    blockers.append("TRUSTED_APPROVAL_VERIFIER_UNAVAILABLE")
    checks["trusted_approval_verification"] = "BLOCKED"
    if provider == "GEMINI":
        blockers.append("JAVA_EXPLICIT_PROVIDER_EVALUATION_CONTRACT_UNAVAILABLE")
        checks["gemini_isolated_contract"] = "BLOCKED"
    checks["approved_target_endpoint"] = "BLOCKED"
    blockers.append("TARGET_ENDPOINT_APPROVAL_UNVERIFIED")

    return RealExecutionPreflight(
        status="BLOCKED" if blockers else "READY",
        provider=provider,
        checked_sample_count=count,
        blockers=tuple(dict.fromkeys(blockers)),
        checks=checks,
    )
