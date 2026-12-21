"""LLM-level, offline-only A/B runner with injected model adapter contracts."""

from __future__ import annotations

import copy
import hashlib
import inspect
import json
import platform
import subprocess
import sys
import time
from dataclasses import dataclass, field, replace
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Protocol
from uuid import uuid4

from app.schemas.local_llm import ContextEvidence
from app.schemas.meeting_summary import MeetingSummary, SCHEMA_VERSION
from app.services.meeting_summary_pipeline import normalize_and_validate_local_summary
from app.services.meeting_summary_prompt import SYSTEM_PROMPT, build_meeting_summary_prompt
from app.services.prompt_registry import PromptRegistryError, render_prompt
from app.services.meeting_summary_references import (
    EvidenceReferenceError,
    verify_short_reference_allowlist,
)

from benchmarks.evaluation_manifest import DatasetManifest, DatasetSample, load_dataset_manifest
from benchmarks.evaluation_authorization import (
    LOCAL_SYNTHETIC_MODE,
    SyntheticFixtureAuthorizationError,
    VerifiedSyntheticDataset,
    authorize_local_synthetic_execution,
)
from benchmarks.evaluation_metrics import (
    MetricResult,
    calculate_action_item_prf,
    calculate_cer,
    calculate_der,
    calculate_evidence_reference_validity,
    calculate_ocr_exact_match,
    calculate_wer,
    unavailable,
)
from benchmarks.evaluation_taxonomy import (
    classify_metric_observations,
    classify_runner_failure,
)


class EvaluationBlocked(RuntimeError):
    """Raised when a caller asks the runner to leave its offline mock boundary."""


class EvaluationAdapterError(RuntimeError):
    def __init__(self, failure_classification: str, code: str):
        super().__init__(code)
        self.failure_classification = failure_classification
        self.code = code


@dataclass(frozen=True)
class EvaluationRequest:
    sample_id: str
    input_type: str
    input_data: Mapping[str, Any]
    prompt_identifier: str
    prompt_version: str
    output_schema_version: str
    input_fingerprint: str
    context_fingerprint: str
    inference_parameters: Mapping[str, Any] = field(default_factory=dict)
    prompt_release_fingerprint: str | None = None
    model_identifier: str | None = None
    model_config_version: str | None = None
    execution_authorization: object | None = field(default=None, repr=False, compare=False)


@dataclass(frozen=True)
class AdapterResponse:
    raw_output: str
    model_identifier: str | None = None
    model_version: str | None = None
    model_config_version: str | None = None
    inference_latency_ms: int | None = None
    input_tokens: int | None = None
    output_tokens: int | None = None
    token_source: str | None = None


class EvaluationAdapter(Protocol):
    provider: str
    is_mock: bool

    def generate(self, request: EvaluationRequest) -> AdapterResponse: ...


@dataclass(frozen=True)
class EvaluationArm:
    provider: str
    model_identifier: str
    model_version: str | None
    model_config_version: str
    adapter: EvaluationAdapter
    inference_parameters: Mapping[str, Any] = field(default_factory=dict)


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _source_revision() -> str | None:
    repo_root = Path(__file__).resolve().parents[2]
    try:
        return subprocess.check_output(
            ["git", "-C", str(repo_root), "rev-parse", "HEAD"],
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=2,
        ).strip()
    except (OSError, subprocess.SubprocessError):
        return None


def _source_tree_clean() -> bool | None:
    repo_root = Path(__file__).resolve().parents[2]
    try:
        status = subprocess.check_output(
            ["git", "-C", str(repo_root), "status", "--porcelain"],
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=2,
        )
        return not status.strip()
    except (OSError, subprocess.SubprocessError):
        return None


def _canonical_fingerprint(value: Any) -> str:
    encoded = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def prompt_release_fingerprint(
    prompt_identifier: str,
    prompt_version: str,
    output_schema_version: str,
    prompt_template: str | None = None,
    prompt_variables: Mapping[str, str] | None = None,
) -> str:
    """Fingerprint the explicit prompt release identity and custom source, if any."""
    if prompt_template is None:
        try:
            release_source = inspect.getsource(build_meeting_summary_prompt)
        except (OSError, TypeError):
            release_source = f"{build_meeting_summary_prompt.__module__}.{build_meeting_summary_prompt.__qualname__}"
    else:
        release_source = prompt_template
    return _canonical_fingerprint({
        "prompt_identifier": prompt_identifier,
        "prompt_version": prompt_version,
        "output_schema_version": output_schema_version,
        "prompt_release_source": release_source,
        "prompt_variables": dict(prompt_variables) if prompt_variables is not None else None,
        "release_kind": "CUSTOM_TEMPLATE" if prompt_template is not None else "CODE_BACKED_RELEASE",
        "trusted_system_prompt_sha256": hashlib.sha256(SYSTEM_PROMPT.encode("utf-8")).hexdigest(),
    })


def _validate_llm_context(sample_id: str, sample_data: Mapping[str, Any]) -> tuple[list[ContextEvidence], list[str]]:
    input_data = sample_data.get("input")
    if not isinstance(input_data, dict):
        raise ValueError(f"{sample_id}: input must be an object")
    if "prompt" in input_data:
        raise ValueError(f"{sample_id}: prompt must be rendered by the pinned Prompt Registry release")
    if not isinstance(input_data.get("system_prompt"), str) or not input_data["system_prompt"].strip():
        raise ValueError(f"{sample_id}: system_prompt must be non-empty text")
    raw_evidence = input_data.get("evidence")
    if not isinstance(raw_evidence, list) or not raw_evidence:
        raise ValueError(f"{sample_id}: evidence must be a non-empty list")
    evidence = [ContextEvidence.model_validate(item) for item in raw_evidence]
    allowed = input_data.get("allowed_source_refs")
    try:
        reference_map = verify_short_reference_allowlist(evidence, allowed)
    except (EvidenceReferenceError, TypeError) as exc:
        raise ValueError(f"{sample_id}: evidence reference allowlist is invalid") from exc
    return list(reference_map.ordered_evidence), allowed


def _collect_short_refs(summary: MeetingSummary) -> list[str]:
    refs = list(summary.executive_summary_refs)
    for section in (summary.key_points, summary.decisions, summary.action_items,
                    summary.open_issues, summary.next_steps, summary.conflicts):
        for item in section:
            refs.extend(item.source_refs)
    return refs


def _result(metric: MetricResult) -> dict[str, Any]:
    return metric.to_dict()


def _calculate_requested_metrics(
    sample: DatasetSample,
    sample_data: Mapping[str, Any],
    parsed_summary: MeetingSummary | None,
    json_valid: bool | None,
    schema_valid: bool | None,
    refs: list[str] | None,
    allowed_refs: list[str],
    output_available: bool,
    *,
    adapter_is_mock: bool = True,
    inference_latency_ms: int | None = None,
    input_tokens: int | None = None,
    output_tokens: int | None = None,
) -> dict[str, dict[str, Any]]:
    ground_truth = sample_data.get("ground_truth") or {}
    metrics: dict[str, dict[str, Any]] = {}
    for name in sample.metrics:
        metric: MetricResult
        if name == "JSON_VALIDITY":
            metric = (MetricResult(name, float(json_valid), "AVAILABLE", int(bool(json_valid)), 1)
                      if json_valid is not None else unavailable(name, "MODEL_OUTPUT_MISSING"))
        elif name == "SCHEMA_VALIDITY":
            metric = (MetricResult(name, float(schema_valid), "AVAILABLE", int(bool(schema_valid)), 1)
                      if schema_valid is not None else unavailable(name, "VALID_JSON_REQUIRED"))
        elif name == "EVIDENCE_REF_VALIDITY":
            metric = calculate_evidence_reference_validity(refs, allowed_refs) if output_available else unavailable(
                name, "MODEL_OUTPUT_MISSING"
            )
        elif name == "ACTION_ITEM_PRF":
            references = ground_truth.get("action_items")
            predictions = [item.model_dump(mode="json") for item in parsed_summary.action_items] if parsed_summary else None
            metric = calculate_action_item_prf(references, predictions)
        elif name == "SUMMARY_RUBRIC":
            # A rubric must be attached to this exact generated output and run; a
            # static sample label is not a rating of either A/B arm.
            metric = unavailable(name, "REVIEWER_RATING_FOR_THIS_OUTPUT_REQUIRED")
        elif name == "WER":
            metric = calculate_wer(ground_truth.get("transcript_text"), ground_truth.get("predicted_transcript"))
        elif name == "CER":
            metric = calculate_cer(ground_truth.get("transcript_text"), ground_truth.get("predicted_transcript"))
        elif name == "DER":
            metric = calculate_der(ground_truth.get("speaker_segments"), ground_truth.get("predicted_speaker_segments"))
        elif name == "OCR_CER":
            cer = calculate_cer(ground_truth.get("ocr_text"), ground_truth.get("predicted_ocr_text"))
            metric = MetricResult("OCR_CER", cer.value, cer.status, cer.numerator, cer.denominator,
                                  cer.reason, cer.details)
        elif name == "OCR_EXACT_MATCH":
            metric = calculate_ocr_exact_match(ground_truth.get("ocr_text"), ground_truth.get("predicted_ocr_text"))
        elif name == "ASSIGNEE_ACCURACY":
            prf = calculate_action_item_prf(ground_truth.get("action_items"),
                                            [item.model_dump(mode="json") for item in parsed_summary.action_items]
                                            if parsed_summary else None)
            value = prf.details.get("assignee_accuracy") if prf.status == "AVAILABLE" else None
            count = prf.details.get("assignee_count", 0)
            metric = MetricResult(name, value, "AVAILABLE" if value is not None else "UNAVAILABLE",
                                  value * count if value is not None else None, count,
                                  reason=None if value is not None else "NO_MATCHED_ASSIGNEE_LABELS")
        elif name == "DEADLINE_ACCURACY":
            prf = calculate_action_item_prf(ground_truth.get("action_items"),
                                            [item.model_dump(mode="json") for item in parsed_summary.action_items]
                                            if parsed_summary else None)
            value = prf.details.get("deadline_accuracy") if prf.status == "AVAILABLE" else None
            count = prf.details.get("deadline_count", 0)
            metric = MetricResult(name, value, "AVAILABLE" if value is not None else "UNAVAILABLE",
                                  value * count if value is not None else None, count,
                                  reason=None if value is not None else "NO_MATCHED_DEADLINE_LABELS")
        elif name == "LATENCY":
            if adapter_is_mock:
                metric = unavailable(name, "MOCK_RUN_DOES_NOT_MEASURE_MODEL_PERFORMANCE")
            elif type(inference_latency_ms) is int and inference_latency_ms >= 0:
                metric = MetricResult(name, float(inference_latency_ms), "AVAILABLE", inference_latency_ms, 1,
                                      details={"measurement_scope": "PER_CALL_LOCAL_CLIENT"})
            else:
                metric = unavailable(name, "INFERENCE_LATENCY_UNAVAILABLE")
        elif name == "TOKENS":
            if adapter_is_mock:
                metric = unavailable(name, "MOCK_RUN_DOES_NOT_MEASURE_MODEL_PERFORMANCE")
            elif (type(input_tokens) is int and input_tokens >= 0
                  and type(output_tokens) is int and output_tokens >= 0):
                total = input_tokens + output_tokens
                metric = MetricResult(name, float(total), "AVAILABLE", total, 1,
                                      details={"input_tokens": input_tokens,
                                               "output_tokens": output_tokens,
                                               "measurement_scope": "PER_CALL_LOCAL_CLIENT"})
            else:
                metric = unavailable(name, "TOKEN_METADATA_INCOMPLETE")
        else:  # Manifest literals make this a defensive boundary.
            metric = unavailable(name, "METRIC_NOT_IMPLEMENTED_FOR_THIS_RUNNER")
        metrics[name] = _result(metric)
    return metrics


def _failed_arm(
    sample: DatasetSample,
    arm: EvaluationArm,
    fingerprint: str,
    classification: str,
    code: str,
    *,
    status: str = "FAILED",
    elapsed_ms: float | None = None,
    context_fingerprint: str | None = None,
    provider_invocation: str = "NOT_INVOKED",
) -> dict[str, Any]:
    observation = classify_runner_failure(sample.sample_id, code)
    return {
        "sample_id": sample.sample_id,
        "provider": arm.provider,
        "provider_invocation": provider_invocation,
        "model_identifier": arm.model_identifier,
        "model_version": arm.model_version,
        "model_config_version": arm.model_config_version,
        "inference_parameters": dict(arm.inference_parameters),
        "status": status,
        "failure_classification": classification,
        "failure_code": code,
        "input_fingerprint": fingerprint,
        "context_fingerprint": context_fingerprint,
        "harness_elapsed_ms": elapsed_ms,
        "inference_latency_ms": None,
        "usage": None,
        "metrics": {name: unavailable(name, code).to_dict() for name in sample.metrics},
        "error_observations": [observation.to_dict()] if observation else [],
    }


def _evaluate_arm(
    sample: DatasetSample,
    sample_data: Mapping[str, Any],
    arm: EvaluationArm,
    request: EvaluationRequest,
    evidence: list[ContextEvidence],
    allowed_refs: list[str],
    *,
    allow_authorized_local: bool = False,
) -> dict[str, Any]:
    if not arm.adapter.is_mock and not allow_authorized_local:
        return _failed_arm(sample, arm, request.input_fingerprint, "EXECUTION_BLOCKED",
                           "REAL_ADAPTERS_DISABLED", status="BLOCKED",
                           context_fingerprint=request.context_fingerprint)
    if allow_authorized_local and (
        arm.provider != "LOCAL" or arm.adapter.provider != "LOCAL" or arm.adapter.is_mock
    ):
        return _failed_arm(sample, arm, request.input_fingerprint, "EXECUTION_BLOCKED",
                           "LOCAL_SYNTHETIC_ADAPTER_REQUIRED", status="BLOCKED",
                           context_fingerprint=request.context_fingerprint)
    if arm.provider not in {"LOCAL", "GEMINI"} or arm.adapter.provider != arm.provider:
        return _failed_arm(sample, arm, request.input_fingerprint, "ADAPTER_CONTRACT_INVALID",
                           "PROVIDER_MISMATCH", status="BLOCKED",
                           context_fingerprint=request.context_fingerprint)
    if sample.data_usage_permission not in {"SYNTHETIC_FIXTURE", "APPROVED_INTERNAL"}:
        return _failed_arm(sample, arm, request.input_fingerprint, "DATA_PERMISSION_BLOCKED",
                           "DATA_USAGE_NOT_APPROVED", status="BLOCKED",
                           context_fingerprint=request.context_fingerprint)

    started = time.perf_counter_ns()
    provider_invocation = "MOCK_ADAPTER" if arm.adapter.is_mock else "NOT_INVOKED"
    try:
        response = arm.adapter.generate(copy.deepcopy(replace(
            request,
            inference_parameters=dict(arm.inference_parameters),
            model_identifier=arm.model_identifier,
            model_config_version=arm.model_config_version,
        )))
        provider_invocation = getattr(arm.adapter, "last_provider_invocation", provider_invocation)
    except EvaluationAdapterError as exc:
        elapsed = (time.perf_counter_ns() - started) / 1_000_000
        return _failed_arm(sample, arm, request.input_fingerprint, exc.failure_classification,
                           exc.code, elapsed_ms=round(elapsed, 4),
                           context_fingerprint=request.context_fingerprint,
                           provider_invocation=getattr(
                               arm.adapter, "last_provider_invocation", provider_invocation
                           ))
    except Exception as exc:  # Do not leak response bodies or exception messages into evaluation reports.
        elapsed = (time.perf_counter_ns() - started) / 1_000_000
        return _failed_arm(sample, arm, request.input_fingerprint, "ADAPTER_ERROR",
                           type(exc).__name__, elapsed_ms=round(elapsed, 4),
                           context_fingerprint=request.context_fingerprint,
                           provider_invocation=getattr(
                               arm.adapter, "last_provider_invocation", provider_invocation
                           ))
    elapsed = (time.perf_counter_ns() - started) / 1_000_000
    if not isinstance(response, AdapterResponse) or not isinstance(response.raw_output, str):
        return _failed_arm(sample, arm, request.input_fingerprint, "ADAPTER_CONTRACT_INVALID",
                           "INVALID_ADAPTER_RESPONSE", elapsed_ms=round(elapsed, 4),
                           context_fingerprint=request.context_fingerprint,
                           provider_invocation=provider_invocation)
    if response.model_identifier is not None and response.model_identifier != arm.model_identifier:
        return _failed_arm(sample, arm, request.input_fingerprint, "ADAPTER_MODEL_MISMATCH",
                           "MODEL_IDENTITY_MISMATCH", elapsed_ms=round(elapsed, 4),
                           context_fingerprint=request.context_fingerprint,
                           provider_invocation=provider_invocation)
    if response.model_config_version is not None and response.model_config_version != arm.model_config_version:
        return _failed_arm(sample, arm, request.input_fingerprint, "ADAPTER_MODEL_MISMATCH",
                           "MODEL_CONFIG_VERSION_MISMATCH", elapsed_ms=round(elapsed, 4),
                           context_fingerprint=request.context_fingerprint)

    try:
        parsed_json = json.loads(response.raw_output)
    except (TypeError, json.JSONDecodeError):
        metrics = _calculate_requested_metrics(
            sample, sample_data, None, False, None, None, allowed_refs,
            output_available=True, adapter_is_mock=arm.adapter.is_mock,
            inference_latency_ms=response.inference_latency_ms,
            input_tokens=response.input_tokens, output_tokens=response.output_tokens,
        )
        return {
            **_failed_arm(sample, arm, request.input_fingerprint, "JSON_INVALID", "INVALID_JSON",
                          elapsed_ms=round(elapsed, 4), context_fingerprint=request.context_fingerprint,
                          provider_invocation=provider_invocation),
            "metrics": metrics,
            "output_sha256": hashlib.sha256(response.raw_output.encode("utf-8")).hexdigest(),
        }

    parsed_summary: MeetingSummary | None = None
    schema_valid: bool | None = None
    refs: list[str] | None = None
    failure_classification = None
    failure_code = None
    try:
        parsed_summary = MeetingSummary.model_validate(parsed_json)
        schema_valid = True
        refs = _collect_short_refs(parsed_summary)
        ref_metric = calculate_evidence_reference_validity(refs, allowed_refs)
        if ref_metric.status == "AVAILABLE" and ref_metric.value != 1.0:
            failure_classification, failure_code = "EVIDENCE_REFERENCE_INVALID", "UNKNOWN_SOURCE_REFERENCE"
        # Run the same normalizer/validator used by local inference after the strict DTO check.
        normalize_and_validate_local_summary(response.raw_output, allowed_refs, evidence)
    except Exception as exc:
        if schema_valid is None:
            schema_valid = False
            failure_classification, failure_code = "SCHEMA_INVALID", "SUMMARY_SCHEMA_VALIDATION"
        elif failure_classification is None:
            failure_classification, failure_code = "SUMMARY_CONTRACT_INVALID", type(exc).__name__

    metrics = _calculate_requested_metrics(
        sample, sample_data, parsed_summary, True, schema_valid, refs, allowed_refs,
        output_available=True, adapter_is_mock=arm.adapter.is_mock,
        inference_latency_ms=response.inference_latency_ms,
        input_tokens=response.input_tokens, output_tokens=response.output_tokens,
    )
    error_observations = [item.to_dict() for item in classify_metric_observations(sample.sample_id, metrics)]
    if failure_code:
        observation = classify_runner_failure(sample.sample_id, failure_code)
        if observation:
            error_observations.insert(0, observation.to_dict())
    status = "FAILED" if failure_classification else "SUCCESS"
    record = {
        "sample_id": sample.sample_id,
        "provider": arm.provider,
        "provider_invocation": provider_invocation,
        "model_identifier": arm.model_identifier,
        "model_version": arm.model_version,
        "model_config_version": arm.model_config_version,
        "inference_parameters": dict(arm.inference_parameters),
        "status": status,
        "failure_classification": failure_classification,
        "failure_code": failure_code,
        "input_fingerprint": request.input_fingerprint,
        "context_fingerprint": request.context_fingerprint,
        "prompt_sha256": hashlib.sha256(request.input_data["prompt"].encode("utf-8")).hexdigest(),
        "harness_elapsed_ms": round(elapsed, 4),
        # Harness elapsed time remains separate from explicitly measured client telemetry.
        "inference_latency_ms": None if arm.adapter.is_mock else response.inference_latency_ms,
        "usage": None if arm.adapter.is_mock else {
            "input_tokens": response.input_tokens,
            "output_tokens": response.output_tokens,
            "token_source": response.token_source,
        },
        "output_sha256": hashlib.sha256(response.raw_output.encode("utf-8")).hexdigest(),
        "metrics": metrics,
        "error_observations": error_observations,
    }
    return record


def run_ab_evaluation(
    manifest_path: str | Path,
    arms: list[EvaluationArm],
    *,
    prompt_identifier: str,
    prompt_version: str,
    prompt_schema_version: str = SCHEMA_VERSION,
    prompt_template: str | None = None,
    prompt_variables: dict[str, str] | None = None,
    execution_mode: str = "MOCK",
) -> dict[str, Any]:
    """Run the existing paired evaluation only through injected mock adapters."""
    if execution_mode != "MOCK":
        raise EvaluationBlocked("paired A/B execution is limited to MOCK mode")
    if prompt_schema_version != SCHEMA_VERSION:
        raise ValueError("the runner only accepts the existing MeetingSummary schema version")
    if len(arms) < 2:
        raise ValueError("A/B evaluation requires at least two explicit arms")
    if len({arm.provider for arm in arms}) != len(arms):
        raise ValueError("each A/B arm must use a distinct provider")
    for value, name in ((prompt_identifier, "prompt_identifier"), (prompt_version, "prompt_version"),
                        (prompt_schema_version, "prompt_schema_version")):
        if not isinstance(value, str) or not value.strip():
            raise ValueError(f"{name} must be provided explicitly")
    if any(not arm.model_identifier or not arm.model_config_version for arm in arms):
        raise ValueError("each arm requires explicit model and configuration identities")
    for arm in arms:
        try:
            json.dumps(dict(arm.inference_parameters), allow_nan=False)
        except (TypeError, ValueError) as exc:
            raise ValueError("inference_parameters must contain finite JSON values") from exc

    if any(not arm.adapter.is_mock for arm in arms):
        raise EvaluationBlocked("paired A/B execution is limited to MOCK adapters")
    manifest, loaded_samples = load_dataset_manifest(manifest_path)
    return _run_loaded_evaluation(
        manifest,
        loaded_samples,
        arms,
        prompt_identifier=prompt_identifier,
        prompt_version=prompt_version,
        prompt_schema_version=prompt_schema_version,
        prompt_template=prompt_template,
        prompt_variables=prompt_variables,
        execution_mode="MOCK",
        allow_authorized_local=False,
    )


def _run_loaded_evaluation(
    manifest: DatasetManifest,
    loaded_samples: Mapping[str, Mapping[str, Any]],
    arms: list[EvaluationArm],
    *,
    prompt_identifier: str,
    prompt_version: str,
    prompt_schema_version: str,
    prompt_template: str | None,
    prompt_variables: dict[str, str] | None,
    execution_mode: str,
    allow_authorized_local: bool,
    execution_metadata: Mapping[str, Any] | None = None,
    execution_grant: object | None = None,
) -> dict[str, Any]:
    """Shared evaluator after the public entry point has completed its gate."""
    started_at = _utc_now()
    results: list[dict[str, Any]] = []
    for sample in manifest.samples:
        sample_data = loaded_samples[sample.sample_id]
        if sample.input_type != "LLM_CONTEXT":
            for arm in arms:
                fingerprint = _canonical_fingerprint(sample_data.get("input"))
                results.append(_failed_arm(sample, arm, fingerprint, "RUNNER_SCOPE_MISMATCH",
                                           "LLM_CONTEXT_REQUIRED", status="BLOCKED"))
            continue
        try:
            evidence, allowed_refs = _validate_llm_context(sample.sample_id, sample_data)
            evidence_blocks = [
                {"source_ref": allowed_refs[index], "source_type": item.source_type, "text": item.text}
                for index, item in enumerate(evidence)
            ]
            registry_options = {}
            if prompt_template is not None or prompt_variables is not None:
                registry_options = {
                    "prompt_identifier": prompt_identifier,
                    "prompt_template": prompt_template,
                    "prompt_variables": prompt_variables,
                }
            rendered_prompt, prompt_manifest = render_prompt(
                prompt_version,
                {"evidence_blocks": evidence_blocks},
                output_schema_version=prompt_schema_version,
                **registry_options,
            )
            if prompt_manifest.identifier != prompt_identifier:
                raise PromptRegistryError("PROMPT_IDENTIFIER_MISMATCH", "run prompt identifier does not match release")
        except Exception as exc:
            for arm in arms:
                fingerprint = _canonical_fingerprint(sample_data.get("input"))
                results.append(_failed_arm(sample, arm, fingerprint, "INVALID_INPUT",
                                           exc.code if isinstance(exc, PromptRegistryError) else type(exc).__name__,
                                           status="INVALID_INPUT"))
            continue
        input_data = sample_data["input"]
        context_fingerprint = _canonical_fingerprint({
            "input_type": sample.input_type,
            "input_data": input_data,
        })
        request_data = {**input_data, "prompt": rendered_prompt}
        fingerprint_payload = {
            "input_type": sample.input_type,
            "input_data": request_data,
            "prompt_identifier": prompt_identifier,
            "prompt_version": prompt_manifest.version,
            "output_schema_version": prompt_schema_version,
        }
        fingerprint = _canonical_fingerprint(fingerprint_payload)
        request = EvaluationRequest(
            sample_id=sample.sample_id,
            input_type=sample.input_type,
            input_data=copy.deepcopy(request_data),
            prompt_identifier=prompt_identifier,
            prompt_version=prompt_manifest.version,
            output_schema_version=prompt_schema_version,
            input_fingerprint=fingerprint,
            context_fingerprint=context_fingerprint,
            prompt_release_fingerprint=prompt_release_fingerprint(
                prompt_identifier,
                prompt_manifest.version,
                prompt_schema_version,
                prompt_template,
                prompt_variables,
            ),
            execution_authorization=execution_grant,
        )
        for arm in arms:
            results.append(_evaluate_arm(
                sample,
                sample_data,
                arm,
                request,
                evidence,
                allowed_refs,
                allow_authorized_local=allow_authorized_local,
            ))

    local_only = execution_mode == LOCAL_SYNTHETIC_MODE
    return {
        "report_status": "LOCAL_ONLY_EVALUATION" if local_only else "MOCK_EVALUATION",
        "execution_mode": execution_mode,
        "comparison_scope": "LOCAL_ONLY_NO_GEMINI_ARM" if local_only else "MOCK_AB",
        "paired_ab_comparison": not local_only,
        "unavailable_arms": ({
            "GEMINI": {"status": "NOT_RUN", "reason": "LOCAL_ONLY_MODE"}
        } if local_only else {}),
        "run_id": str(uuid4()),
        "started_at": started_at,
        "completed_at": _utc_now(),
        "dataset": {"dataset_id": manifest.dataset_id, "dataset_version": manifest.dataset_version,
                    "sample_count": len(manifest.samples)},
        "protocol": "smartrec.llm-evaluation.v1" if local_only else "smartrec.llm-ab-evaluation.v1",
        "prompt": {"identifier": prompt_identifier,
                   "version": prompt_version,
                   "output_schema_version": prompt_schema_version,
                   "release_fingerprint": prompt_release_fingerprint(
                       prompt_identifier, prompt_version, prompt_schema_version,
                       prompt_template, prompt_variables,
                   ),
                   "template_sha256": hashlib.sha256(prompt_template.encode("utf-8")).hexdigest()
                   if prompt_template is not None else None},
        "source_revision": _source_revision(),
        "source_tree_clean": _source_tree_clean(),
        "environment": {"python": sys.version.split()[0], "platform": platform.platform()},
        "arms": [{"provider": arm.provider, "model_identifier": arm.model_identifier,
                  "model_version": arm.model_version, "model_config_version": arm.model_config_version,
                  "inference_parameters": dict(arm.inference_parameters),
                  "adapter_mode": (
                      "MOCK" if arm.adapter.is_mock
                      else "LOCAL_SYNTHETIC" if local_only
                      else "BLOCKED_REAL_ADAPTER"
                  )}
                 for arm in arms],
        "execution_authorization": dict(execution_metadata or {}),
        "provider_invocations": sorted({item.get("provider_invocation", "UNKNOWN") for item in results}),
        "external_provider_calls": 0,
        "production_callbacks": 0,
        "production_usage_writes": 0,
        "results": results,
    }


def run_local_synthetic_evaluation(
    manifest_path: str | Path,
    arm: EvaluationArm,
    *,
    execution_mode: str,
    prompt_identifier: str,
    prompt_version: str,
    prompt_schema_version: str = SCHEMA_VERSION,
    request_bound: int,
    timeout_seconds: float,
    output_dir: str | Path,
) -> dict[str, Any]:
    """Execute one Local arm only after runtime fixture/config authorization.

    This is intentionally separate from ``run_ab_evaluation``. No Gemini arm
    is fabricated and no mock output can stand in for an unavailable provider.
    """
    if execution_mode != LOCAL_SYNTHETIC_MODE:
        raise EvaluationBlocked("explicit LOCAL_SYNTHETIC mode is required")
    from benchmarks.local_llm_evaluation_adapter import LocalLLMEvaluationAdapter

    if (arm.provider != "LOCAL"
            or not isinstance(arm.adapter, LocalLLMEvaluationAdapter)
            or arm.adapter.is_mock):
        raise EvaluationBlocked("a single existing LocalLLMClient adapter is required")
    config = arm.adapter.config
    try:
        config.validate()
        if (arm.model_identifier != config.model_identifier
                or arm.model_config_version != config.model_config_version
                or dict(arm.inference_parameters) != dict(config.inference_parameters)
                or prompt_identifier != config.prompt_identifier
                or prompt_version != config.prompt_version
                or prompt_schema_version != config.output_schema_version
                or timeout_seconds != config.timeout_seconds):
            raise SyntheticFixtureAuthorizationError("FROZEN_CONFIGURATION_MISMATCH")
        verified: VerifiedSyntheticDataset = authorize_local_synthetic_execution(
            manifest_path,
            execution_mode=execution_mode,
            model_identifier=config.model_identifier,
            model_config_version=config.model_config_version,
            prompt_identifier=config.prompt_identifier,
            prompt_version=config.prompt_version,
            output_schema_version=config.output_schema_version,
            prompt_release_fingerprint=config.prompt_release_fingerprint,
            endpoint=config.endpoint,
            inference_parameters=config.inference_parameters,
            request_bound=request_bound,
            timeout_seconds=config.timeout_seconds,
            connect_timeout_seconds=config.connect_timeout_seconds,
            output_dir=output_dir,
        )
    except (SyntheticFixtureAuthorizationError, ValueError) as exc:
        code = str(exc) or type(exc).__name__
        raise EvaluationBlocked(code) from exc

    return _run_loaded_evaluation(
        verified.manifest,
        verified.samples,
        [arm],
        prompt_identifier=prompt_identifier,
        prompt_version=prompt_version,
        prompt_schema_version=prompt_schema_version,
        prompt_template=config.prompt_template,
        prompt_variables=dict(config.prompt_variables) if config.prompt_variables is not None else None,
        execution_mode=LOCAL_SYNTHETIC_MODE,
        allow_authorized_local=True,
        execution_metadata={
            "scope": "PINNED_SYNTHETIC_FIXTURE_ONLY",
            "fixture_id": verified.manifest.dataset_id,
            "fixture_version": verified.manifest.dataset_version,
            "manifest_sha256": verified.manifest_sha256,
            "artifact_sha256": dict(verified.artifact_sha256),
            "approved_endpoint": config.endpoint,
            "request_bound": request_bound,
            "timeout_seconds": timeout_seconds,
        },
        execution_grant=verified.execution_grant,
    )
