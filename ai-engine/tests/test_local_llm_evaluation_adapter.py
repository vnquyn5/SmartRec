from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock

import pytest
import requests
from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.meeting_summary_prompt import PROMPT_VERSION, SYSTEM_PROMPT
from app.services.local_llm_client import LocalLLMClient
from app.services.prompt_guardrail import GUARDRAIL_POLICY_VERSION, failed_assessment
from benchmarks.evaluation_runner import (
    EvaluationAdapterError,
    EvaluationArm,
    run_ab_evaluation,
)
from benchmarks.evaluation_authorization import authorize_local_synthetic_execution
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
    session = requests.Session()
    session.trust_env = False
    session.proxies.clear()
    client = LocalLLMClient(
        endpoint=config.endpoint,
        model=config.model_identifier,
        timeout_seconds=config.timeout_seconds,
        connect_timeout_seconds=config.connect_timeout_seconds,
        session=session,
        require_loopback=True,
    )
    return LocalLLMEvaluationAdapter(config, client=client), config


def _authorized_request(request, config):
    verified = authorize_local_synthetic_execution(
        MANIFEST,
        execution_mode="LOCAL_SYNTHETIC",
        model_identifier=config.model_identifier,
        model_config_version=config.model_config_version,
        prompt_identifier=config.prompt_identifier,
        prompt_version=config.prompt_version,
        output_schema_version=config.output_schema_version,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
        endpoint=config.endpoint,
        inference_parameters=config.inference_parameters,
        request_bound=2,
        timeout_seconds=config.timeout_seconds,
        connect_timeout_seconds=config.connect_timeout_seconds,
        output_dir=Path("/tmp/smartrec-evaluation-adapter-tests"),
    )
    return replace(request, execution_authorization=verified.execution_grant)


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
    monkeypatch.setattr(adapter.client.session, "post", post)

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
    request = _authorized_request(request, config)
    monkeypatch.setattr(
        "benchmarks.local_llm_evaluation_adapter.assess_prompt_injection",
        lambda evidence: failed_assessment(),
    )
    post = Mock()
    monkeypatch.setattr(adapter.client.session, "post", post)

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
    request = _authorized_request(request, config)
    post = Mock()
    monkeypatch.setattr(adapter.client.session, "post", post)

    with pytest.raises(EvaluationAdapterError) as error:
        adapter.generate(request)

    assert error.value.code == "RENDERED_PROMPT_MISMATCH"
    post.assert_not_called()


def test_adapter_real_invocation_stays_blocked_without_runtime_grant(monkeypatch):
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
    monkeypatch.setattr(adapter.client.session, "post", post)

    with pytest.raises(EvaluationAdapterError) as error:
        adapter.generate(request)

    assert error.value.failure_classification == "EXECUTION_BLOCKED"
    assert error.value.code == "LOCAL_SYNTHETIC_RUNTIME_AUTHORIZATION_REQUIRED"
    post.assert_not_called()


def test_runtime_grant_is_bound_to_verified_fixture_context(monkeypatch):
    request = _request()
    adapter, config = _adapter(request)
    request = replace(
        request,
        model_identifier=MODEL,
        model_config_version=config.model_config_version,
        inference_parameters=PARAMETERS,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
    )
    request = _authorized_request(request, config)
    changed_input = {
        **request.input_data,
        "evidence": [{**request.input_data["evidence"][0], "text": "unverified content"}],
    }
    request = replace(request, input_data=changed_input)
    post = Mock()
    monkeypatch.setattr(adapter.client.session, "post", post)

    with pytest.raises(EvaluationAdapterError) as error:
        adapter.generate(request)

    assert error.value.code == "LOCAL_SYNTHETIC_RUNTIME_AUTHORIZATION_REQUIRED"
    post.assert_not_called()


def test_runtime_grant_allows_only_one_provider_attempt_per_sample(monkeypatch):
    request = _request()
    adapter, config = _adapter(request)
    request = replace(
        request,
        model_identifier=MODEL,
        model_config_version=config.model_config_version,
        inference_parameters=PARAMETERS,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
    )
    request = _authorized_request(request, config)
    response = Mock()
    response.status_code = 200
    response.history = []
    response.raise_for_status.return_value = None
    response.json.return_value = {"response": "{}", "prompt_eval_count": 2, "eval_count": 1}
    post = Mock(return_value=response)
    monkeypatch.setattr(adapter.client.session, "post", post)

    adapter.generate(request)
    with pytest.raises(EvaluationAdapterError) as error:
        adapter.generate(request)

    assert error.value.code == "LOCAL_SYNTHETIC_REQUEST_BOUND_EXCEEDED"
    assert post.call_count == 1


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
