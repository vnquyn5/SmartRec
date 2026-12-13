"""Explicit LocalLLMClient adapter contract for isolated evaluation tooling.

The A/B runner intentionally does not enable this non-mock adapter. A future
execution entry point must pass the separate real-execution preflight first.
"""

from __future__ import annotations

import math
import ipaddress
from dataclasses import dataclass
from typing import Any, Mapping
from urllib.parse import urlsplit

from app.schemas.local_llm import ContextEvidence
from app.core.model_registry import ModelRegistry, ModelRegistryError
from app.services.meeting_summary_prompt import SYSTEM_PROMPT
from app.services.meeting_summary_references import (
    EvidenceReferenceError,
    verify_short_reference_allowlist,
)
from app.services.prompt_guardrail import (
    GUARDRAIL_POLICY_VERSION,
    PromptGuardrailAssessment,
    assess_prompt_injection,
)
from app.services.llm_runtime_config import configuration_version_for
from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.prompt_registry import PromptRegistryError, render_prompt
from benchmarks.evaluation_runner import (
    AdapterResponse,
    EvaluationAdapterError,
    EvaluationRequest,
    prompt_release_fingerprint,
)


SUPPORTED_EVALUATION_MODELS = frozenset({
    "qwen2.5:7b-instruct-q4_K_M",
    "qwen2.5:3b-instruct-q4_K_M",
})


@dataclass(frozen=True)
class FrozenLocalLLMConfig:
    """All model, prompt, endpoint and inference choices for one A/B arm."""

    model_identifier: str
    model_config_version: str
    prompt_identifier: str
    prompt_version: str
    output_schema_version: str
    prompt_release_fingerprint: str
    prompt_template: str | None
    prompt_variables: Mapping[str, str] | None
    endpoint: str
    inference_parameters: Mapping[str, Any]
    timeout_seconds: float
    connect_timeout_seconds: float

    def validate(self) -> None:
        if self.model_identifier not in SUPPORTED_EVALUATION_MODELS:
            raise ValueError("unsupported pinned local evaluation model")
        if self.model_config_version != configuration_version_for(self.model_identifier):
            raise ValueError("pinned local model configuration does not match model identity")
        try:
            registered = ModelRegistry().models
        except (ModelRegistryError, OSError) as exc:
            raise ValueError("existing model registry is unavailable") from exc
        if not any(
            model.get("model_identifier") == self.model_identifier
            and model.get("runtime") == "local"
            and model.get("provider") == "ollama"
            and model.get("status") == "enabled"
            and "smartrec.ai.meeting-summary.v1" in model.get("compatibility", [])
            for model in registered
        ):
            raise ValueError("pinned local model is not enabled for MeetingSummary in Model Registry")
        if not all(isinstance(value, str) and value.strip() for value in (
            self.prompt_identifier,
            self.prompt_version,
            self.output_schema_version,
            self.prompt_release_fingerprint,
            self.endpoint,
        )):
            raise ValueError("prompt, schema, fingerprint and target endpoint must be explicit")
        if self.output_schema_version != SCHEMA_VERSION:
            raise ValueError("local evaluation supports only the existing MeetingSummary schema")
        if self.prompt_template is None and self.prompt_variables is not None:
            raise ValueError("prompt variables require a pinned template")
        if self.prompt_template is not None and self.prompt_variables is None:
            raise ValueError("a pinned template requires its variable manifest")
        if self.prompt_release_fingerprint != prompt_release_fingerprint(
            self.prompt_identifier,
            self.prompt_version,
            self.output_schema_version,
            self.prompt_template,
            self.prompt_variables,
        ):
            raise ValueError("prompt release fingerprint does not match frozen source")
        parsed_endpoint = urlsplit(self.endpoint)
        host = parsed_endpoint.hostname
        loopback = host == "localhost"
        if host:
            try:
                loopback = loopback or ipaddress.ip_address(host).is_loopback
            except ValueError:
                pass
        if (parsed_endpoint.scheme not in {"http", "https"} or not loopback
                or parsed_endpoint.username is not None or parsed_endpoint.password is not None
                or parsed_endpoint.path != "/api/generate"
                or parsed_endpoint.query or parsed_endpoint.fragment):
            raise ValueError("local evaluation target must be an explicit loopback Ollama endpoint")
        if not (0 < self.timeout_seconds <= 180 and 0 < self.connect_timeout_seconds <= 10):
            raise ValueError("local evaluation timeouts are outside the bounded range")
        params = dict(self.inference_parameters)
        if set(params) != {"temperature", "max_tokens"}:
            raise ValueError("temperature and max_tokens must be explicitly pinned")
        temperature = params["temperature"]
        max_tokens = params["max_tokens"]
        if (isinstance(temperature, bool) or not isinstance(temperature, (int, float))
                or not math.isfinite(temperature) or not 0 <= temperature <= 2):
            raise ValueError("temperature is invalid")
        if type(max_tokens) is not int or not 1 <= max_tokens <= 8192:
            raise ValueError("max_tokens is invalid")


@dataclass(frozen=True)
class LocalLLMCall:
    """Validated call arguments, returned without invoking a provider."""

    sample_id: str
    input_fingerprint: str
    context_fingerprint: str
    prompt: str
    system_prompt: str
    temperature: float
    max_tokens: int
    allowed_source_refs: tuple[str, ...]
    prompt_identifier: str
    prompt_version: str
    prompt_release_fingerprint: str
    output_schema_version: str
    model_identifier: str
    model_config_version: str
    guardrail_policy_version: str


class LocalLLMEvaluationAdapter:
    """Prepared LocalLLMClient adapter; invocation stays fail-closed in WP-05E."""

    provider = "LOCAL"
    is_mock = False

    def __init__(self, config: FrozenLocalLLMConfig):
        config.validate()
        self.config = config

    def prepare_call(self, request: EvaluationRequest) -> LocalLLMCall:
        """Validate a frozen sample and prepare LocalLLMClient arguments only."""
        config = self.config
        if (request.model_identifier != config.model_identifier
                or request.model_config_version != config.model_config_version
                or request.prompt_identifier != config.prompt_identifier
                or request.prompt_version != config.prompt_version
                or request.output_schema_version != config.output_schema_version
                or request.prompt_release_fingerprint != config.prompt_release_fingerprint
                or dict(request.inference_parameters) != dict(config.inference_parameters)):
            raise EvaluationAdapterError("PINNED_CONFIGURATION_MISMATCH", "FROZEN_CONFIG_MISMATCH")

        prompt = request.input_data.get("prompt")
        raw_evidence = request.input_data.get("evidence")
        allowed_refs = request.input_data.get("allowed_source_refs")
        if not isinstance(prompt, str) or not prompt.strip():
            raise EvaluationAdapterError("INVALID_INPUT", "RENDERED_PROMPT_REQUIRED")
        if not isinstance(raw_evidence, list) or not raw_evidence:
            raise EvaluationAdapterError("INVALID_INPUT", "EVIDENCE_REQUIRED")
        try:
            evidence = [ContextEvidence.model_validate(item) for item in raw_evidence]
            reference_map = verify_short_reference_allowlist(evidence, allowed_refs)
        except (ValueError, TypeError, EvidenceReferenceError) as exc:
            raise EvaluationAdapterError("INVALID_INPUT", "EVIDENCE_ALLOWLIST_INVALID") from exc

        evidence_blocks = [
            {"source_ref": allowed_refs[index], "source_type": item.source_type, "text": item.text}
            for index, item in enumerate(reference_map.ordered_evidence)
        ]
        registry_options = {}
        if config.prompt_template is not None or config.prompt_variables is not None:
            registry_options = {
                "prompt_identifier": config.prompt_identifier,
                "prompt_template": config.prompt_template,
                "prompt_variables": dict(config.prompt_variables or {}),
            }
        try:
            frozen_prompt, prompt_manifest = render_prompt(
                config.prompt_version,
                {"evidence_blocks": evidence_blocks},
                output_schema_version=config.output_schema_version,
                **registry_options,
            )
        except (PromptRegistryError, TypeError, ValueError) as exc:
            raise EvaluationAdapterError("PINNED_CONFIGURATION_MISMATCH", "PROMPT_RELEASE_UNAVAILABLE") from exc
        if prompt_manifest.identifier != config.prompt_identifier or frozen_prompt != prompt:
            raise EvaluationAdapterError("PINNED_CONFIGURATION_MISMATCH", "RENDERED_PROMPT_MISMATCH")

        try:
            assessment = assess_prompt_injection([item.text for item in reference_map.ordered_evidence])
        except Exception as exc:
            raise EvaluationAdapterError("SECURITY_REJECTION", "GUARDRAIL_ASSESSMENT_FAILED") from exc
        if (not isinstance(assessment, PromptGuardrailAssessment)
                or assessment.assessment_status != "ASSESSED"
                or assessment.decision != "PROCESS_AS_UNTRUSTED_DATA"
                or assessment.policy_version != GUARDRAIL_POLICY_VERSION):
            raise EvaluationAdapterError("SECURITY_REJECTION", "GUARDRAIL_ASSESSMENT_FAILED")

        return LocalLLMCall(
            sample_id=request.sample_id,
            input_fingerprint=request.input_fingerprint,
            context_fingerprint=request.context_fingerprint,
            prompt=prompt,
            # Never accept a system prompt from dataset or caller supplied input.
            system_prompt=SYSTEM_PROMPT,
            temperature=config.inference_parameters["temperature"],
            max_tokens=config.inference_parameters["max_tokens"],
            allowed_source_refs=tuple(allowed_refs),
            prompt_identifier=request.prompt_identifier,
            prompt_version=request.prompt_version,
            prompt_release_fingerprint=request.prompt_release_fingerprint or "",
            output_schema_version=request.output_schema_version,
            model_identifier=config.model_identifier,
            model_config_version=config.model_config_version,
            guardrail_policy_version=GUARDRAIL_POLICY_VERSION,
        )

    def generate(self, request: EvaluationRequest) -> AdapterResponse:
        """Fail closed because no trusted data/endpoint approval verifier exists."""
        self.prepare_call(request)
        raise EvaluationAdapterError(
            "EXECUTION_BLOCKED", "TRUSTED_APPROVAL_VERIFIER_UNAVAILABLE"
        )


def frozen_config_for_request(
    *,
    model_identifier: str,
    prompt_identifier: str,
    prompt_version: str,
    output_schema_version: str,
    prompt_template: str | None,
    prompt_variables: Mapping[str, str] | None,
    endpoint: str,
    inference_parameters: Mapping[str, Any],
    timeout_seconds: float = 180,
    connect_timeout_seconds: float = 5,
) -> FrozenLocalLLMConfig:
    """Build a fully explicit local arm; this does not approve or run it."""
    result = FrozenLocalLLMConfig(
        model_identifier=model_identifier,
        model_config_version=configuration_version_for(model_identifier),
        prompt_identifier=prompt_identifier,
        prompt_version=prompt_version,
        output_schema_version=output_schema_version,
        prompt_release_fingerprint=prompt_release_fingerprint(
            prompt_identifier,
            prompt_version,
            output_schema_version,
            prompt_template,
            prompt_variables,
        ),
        prompt_template=prompt_template,
        prompt_variables=dict(prompt_variables) if prompt_variables is not None else None,
        endpoint=endpoint,
        inference_parameters=dict(inference_parameters),
        timeout_seconds=timeout_seconds,
        connect_timeout_seconds=connect_timeout_seconds,
    )
    result.validate()
    return result
