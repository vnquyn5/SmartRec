from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock

import pytest
from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.meeting_summary_prompt import PROMPT_VERSION, SYSTEM_PROMPT
from app.services.prompt_guardrail import GUARDRAIL_POLICY_VERSION, failed_assessment
from benchmarks.evaluation_runner import (
    EvaluationAdapterError,
    EvaluationArm,
    run_ab_evaluation,
)
from benchmarks.local_llm_evaluation_adapter import (
    LocalLLMEvaluationAdapter,
    frozen_config_for_request,
)
from benchmarks.mock_adapters import FixedOutputMockAdapter


MANIFEST = Path(__file__).parent / "fixtures" / "evaluation" / "synthetic_dataset_manifest.json"
ENDPOINT = "http://127.0.0.1:11434/api/generate"
MODEL = "qwen2.5:7b-instruct-q4_K_M"
PARAMETERS = {"temperature": 0.1, "max_tokens": 2048}


def _request():
    mock_arms = [
        EvaluationArm("LOCAL", "mock-local", None, "mock-config", FixedOutputMockAdapter(
            "LOCAL", "mock-local", "mock-config", {"SYN-LLM-001": "{}", "SYN-LLM-002": "{}"}
        )),
        EvaluationArm("GEMINI", "mock-gemini", None, "mock-config", FixedOutputMockAdapter(
            "GEMINI", "mock-gemini", "mock-config", {"SYN-LLM-001": "{}", "SYN-LLM-002": "{}"}
        )),
    ]
    run_ab_evaluation(
        MANIFEST, mock_arms, prompt_identifier="meeting-summary", prompt_version=PROMPT_VERSION
    )
    return mock_arms[0].adapter.requests[0]


def _adapter(request):
    config = frozen_config_for_request(
        model_identifier=MODEL,
        prompt_identifier=request.prompt_identifier,
        prompt_version=request.prompt_version,
        output_schema_version=request.output_schema_version,
        prompt_template=None,
        prompt_variables=None,
        endpoint=ENDPOINT,
        inference_parameters=PARAMETERS,
    )
    return LocalLLMEvaluationAdapter(config), config


def test_local_adapter_prepares_client_call_with_pinned_inputs_without_invoking_provider(monkeypatch):
    request = _request()
    adapter, config = _adapter(request)
    request = replace(
        request,
        model_identifier=MODEL,
        model_config_version=config.model_config_version,
        inference_parameters=PARAMETERS,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
    )
    post = Mock()
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    call = adapter.prepare_call(request)

    assert call.prompt == request.input_data["prompt"]
    assert call.system_prompt == SYSTEM_PROMPT
    assert call.sample_id == request.sample_id
    assert call.model_identifier == MODEL
    assert call.model_config_version == config.model_config_version
    assert call.allowed_source_refs == ("S1", "S2")
    assert call.prompt_release_fingerprint == config.prompt_release_fingerprint
    assert call.output_schema_version == SCHEMA_VERSION
    assert call.guardrail_policy_version == GUARDRAIL_POLICY_VERSION
    assert call.temperature == 0.1 and call.max_tokens == 2048
    post.assert_not_called()


def test_guardrail_failure_blocks_before_local_client(monkeypatch):
    request = _request()
    adapter, config = _adapter(request)
    request = replace(
        request,
        model_identifier=MODEL,
        model_config_version=config.model_config_version,
        inference_parameters=PARAMETERS,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
    )
    monkeypatch.setattr(
        "benchmarks.local_llm_evaluation_adapter.assess_prompt_injection",
        lambda evidence: failed_assessment(),
    )
    post = Mock()
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    with pytest.raises(EvaluationAdapterError) as error:
        adapter.generate(request)

    assert error.value.code == "GUARDRAIL_ASSESSMENT_FAILED"
    post.assert_not_called()


def test_adapter_rejects_rendered_prompt_that_does_not_match_frozen_release(monkeypatch):
    request = _request()
    adapter, config = _adapter(request)
    request = replace(
        request,
        input_data={**request.input_data, "prompt": "un-pinned replacement prompt"},
        model_identifier=MODEL,
        model_config_version=config.model_config_version,
        inference_parameters=PARAMETERS,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
    )
    post = Mock()
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    with pytest.raises(EvaluationAdapterError) as error:
        adapter.generate(request)

    assert error.value.code == "RENDERED_PROMPT_MISMATCH"
    post.assert_not_called()


def test_adapter_real_invocation_stays_blocked_without_trusted_approval_verifier(monkeypatch):
    request = _request()
    adapter, config = _adapter(request)
    request = replace(
        request,
        model_identifier=MODEL,
        model_config_version=config.model_config_version,
        inference_parameters=PARAMETERS,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
    )
    post = Mock()
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    with pytest.raises(EvaluationAdapterError) as error:
        adapter.generate(request)

    assert error.value.failure_classification == "EXECUTION_BLOCKED"
    assert error.value.code == "TRUSTED_APPROVAL_VERIFIER_UNAVAILABLE"
    post.assert_not_called()


def test_frozen_local_config_rejects_unpinned_parameters_and_unbounded_timeout():
    request = _request()
    with pytest.raises(ValueError):
        frozen_config_for_request(
            model_identifier=MODEL,
            prompt_identifier=request.prompt_identifier,
            prompt_version=request.prompt_version,
            output_schema_version=SCHEMA_VERSION,
            prompt_template=None,
            prompt_variables=None,
            endpoint=ENDPOINT,
            inference_parameters={"temperature": 0.1},
        )
    with pytest.raises(ValueError):
        frozen_config_for_request(
            model_identifier=MODEL,
            prompt_identifier=request.prompt_identifier,
            prompt_version=request.prompt_version,
            output_schema_version=SCHEMA_VERSION,
            prompt_template=None,
            prompt_variables=None,
            endpoint=ENDPOINT,
            inference_parameters=PARAMETERS,
            timeout_seconds=181,
        )
    with pytest.raises(ValueError):
        frozen_config_for_request(
            model_identifier=MODEL,
            prompt_identifier=request.prompt_identifier,
            prompt_version=request.prompt_version,
            output_schema_version=SCHEMA_VERSION,
            prompt_template=None,
            prompt_variables=None,
            endpoint="https://provider.example/api/generate",
            inference_parameters=PARAMETERS,
        )
