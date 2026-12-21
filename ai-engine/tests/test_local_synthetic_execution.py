import json
import hashlib
from dataclasses import FrozenInstanceError, replace
from pathlib import Path
from unittest.mock import Mock

import pytest
import requests
from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.local_llm_client import LocalLLMClient, LocalLLMError
from app.services.meeting_summary_prompt import PROMPT_VERSION, SYSTEM_PROMPT
from benchmarks.evaluation_authorization import APPROVED_LOCAL_ENDPOINT
import benchmarks.evaluation_authorization as evaluation_authorization
from benchmarks.evaluation_report import build_report, compare_runs, render_markdown, write_report
from benchmarks.evaluation_preflight import check_local_synthetic_preflight
from benchmarks.evaluation_runner import (
    EvaluationArm,
    EvaluationAdapterError,
    EvaluationBlocked,
    run_local_synthetic_evaluation,
)
from benchmarks.local_llm_evaluation_adapter import (
    LocalLLMEvaluationAdapter,
    frozen_config_for_request,
)
from benchmarks.run_synthetic_evaluation import build_mock_arms


FIXTURE = Path(__file__).parent / "fixtures" / "evaluation" / "synthetic_dataset_manifest.json"
MODEL = "qwen2.5:7b-instruct-q4_K_M"
PARAMETERS = {"temperature": 0.1, "max_tokens": 2048}


class FakeLocalSession(requests.Session):
    is_mock = True
    trust_env = True
    proxies = {"http": "http://proxy.invalid:8080"}

    def __init__(self, outputs=None, error=None, response_metadata=None):
        super().__init__()
        self.trust_env = True
        self.proxies = {"http": "http://proxy.invalid:8080"}
        self.outputs = list(outputs or ["{}", "{}"])
        self.error = error
        self.response_metadata = response_metadata or {}
        self.calls = []

    def post(self, url, **kwargs):
        self.calls.append((url, kwargs))
        if self.error:
            raise self.error
        body = {"response": self.outputs.pop(0), **self.response_metadata}
        response = Mock()
        response.status_code = 200
        response.history = []
        response.raise_for_status.return_value = None
        response.json.return_value = body
        return response


def _build_adapter(session=None, *, endpoint=APPROVED_LOCAL_ENDPOINT):
    config = frozen_config_for_request(
        model_identifier=MODEL,
        prompt_identifier="meeting-summary",
        prompt_version=PROMPT_VERSION,
        output_schema_version=SCHEMA_VERSION,
        prompt_template=None,
        prompt_variables=None,
        endpoint=endpoint,
        inference_parameters=PARAMETERS,
    )
    session = session or FakeLocalSession()
    local_client = LocalLLMClient(
        endpoint=config.endpoint,
        model=config.model_identifier,
        timeout_seconds=config.timeout_seconds,
        connect_timeout_seconds=config.connect_timeout_seconds,
        session=session,
        require_loopback=True,
    )
    local_client.is_mock = True
    return LocalLLMEvaluationAdapter(config, client=local_client), config


def _local_run(adapter, config, output_dir, *, manifest=FIXTURE, mode="LOCAL_SYNTHETIC"):
    arm = EvaluationArm(
        "LOCAL",
        config.model_identifier,
        None,
        config.model_config_version,
        adapter,
        config.inference_parameters,
    )
    return run_local_synthetic_evaluation(
        manifest,
        arm,
        execution_mode=mode,
        prompt_identifier=config.prompt_identifier,
        prompt_version=config.prompt_version,
        prompt_schema_version=config.output_schema_version,
        request_bound=2,
        timeout_seconds=config.timeout_seconds,
        output_dir=output_dir,
    )


def _valid_outputs():
    adapter = build_mock_arms()[0].adapter
    return [adapter.outputs["SYN-LLM-001"], adapter.outputs["SYN-LLM-002"]]


def test_local_preflight_checks_scope_without_invoking_transport(tmp_path):
    session = FakeLocalSession()
    adapter, config = _build_adapter(session)

    preflight = check_local_synthetic_preflight(
        FIXTURE,
        execution_mode="LOCAL_SYNTHETIC",
        model_identifier=config.model_identifier,
        model_config_version=config.model_config_version,
        prompt_identifier=config.prompt_identifier,
        prompt_version=config.prompt_version,
        prompt_schema_version=config.output_schema_version,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
        endpoint=config.endpoint,
        inference_parameters=config.inference_parameters,
        request_bound=2,
        timeout_seconds=config.timeout_seconds,
        connect_timeout_seconds=config.connect_timeout_seconds,
        output_dir=tmp_path,
    )

    assert preflight.status == "READY"
    assert preflight.checked_sample_count == 2
    assert preflight.checks["provider_call"] == "NOT_RUN"
    assert session.calls == []


def test_local_synthetic_runtime_uses_frozen_config_and_mocked_client(tmp_path):
    fake = FakeLocalSession(_valid_outputs(), response_metadata={"prompt_eval_count": 17, "eval_count": 9})
    adapter, config = _build_adapter(fake)

    run = _local_run(adapter, config, tmp_path)

    assert run["execution_mode"] == "LOCAL_SYNTHETIC"
    assert run["report_status"] == "LOCAL_ONLY_EVALUATION"
    assert run["comparison_scope"] == "LOCAL_ONLY_NO_GEMINI_ARM"
    assert run["paired_ab_comparison"] is False
    assert run["unavailable_arms"]["GEMINI"]["status"] == "NOT_RUN"
    assert run["production_callbacks"] == run["production_usage_writes"] == 0
    assert run["external_provider_calls"] == 0
    assert run["provider_invocations"] == ["MOCKED_LOCAL_CLIENT"]
    assert [item["status"] for item in run["results"]] == ["SUCCESS", "SUCCESS"]
    assert [item["provider_invocation"] for item in run["results"]] == [
        "MOCKED_LOCAL_CLIENT", "MOCKED_LOCAL_CLIENT"
    ]
    payload = fake.calls[0][1]["json"]
    assert payload["model"] == MODEL
    assert payload["options"]["temperature"] == PARAMETERS["temperature"]
    assert payload["options"]["num_predict"] == PARAMETERS["max_tokens"]
    assert payload["system"] == SYSTEM_PROMPT
    assert payload["format"]["properties"]["executive_summary_refs"]["items"]["enum"] == ["S1", "S2"]
    assert payload["prompt"]
    assert all(item["model_config_version"] == config.model_config_version for item in run["results"])
    with pytest.raises(FrozenInstanceError):
        config.model_identifier = "changed-model"
    with pytest.raises(TypeError):
        config.inference_parameters["temperature"] = 0.9

    report = build_report(run)
    markdown = render_markdown(report)
    assert "not an A/B comparison" in markdown
    assert "MOCKED_LOCAL_CLIENT" in markdown
    assert "LOCAL_LLM_CLIENT" in markdown
    with pytest.raises(ValueError, match="cannot be represented as an A/B"):
        compare_runs(run, run)
    json_path, markdown_path = write_report(report, tmp_path / "reports")
    assert json_path.name.startswith("local_synthetic_evaluation_")
    assert markdown_path.name.startswith("local_synthetic_evaluation_")


def test_direct_adapter_call_without_runtime_grant_is_blocked_before_client():
    fake = FakeLocalSession()
    adapter, config = _build_adapter(fake)
    # A mock runner request has no Local synthetic runtime grant.
    mock_arms = build_mock_arms()
    from benchmarks.evaluation_runner import run_ab_evaluation

    run_ab_evaluation(
        FIXTURE,
        mock_arms,
        prompt_identifier="meeting-summary",
        prompt_version=PROMPT_VERSION,
    )
    request = mock_arms[0].adapter.requests[0]
    request = replace(
        request,
        model_identifier=config.model_identifier,
        model_config_version=config.model_config_version,
        inference_parameters=config.inference_parameters,
        prompt_release_fingerprint=config.prompt_release_fingerprint,
    )

    with pytest.raises(EvaluationAdapterError, match="LOCAL_SYNTHETIC_RUNTIME_AUTHORIZATION_REQUIRED"):
        adapter.generate(request)
    assert fake.calls == []


def test_unverified_fixture_and_checksum_mismatch_block_before_provider(tmp_path, monkeypatch):
    fake = FakeLocalSession()
    adapter, config = _build_adapter(fake)
    copied_manifest = tmp_path / "manifest.json"
    copied_manifest.write_bytes(FIXTURE.read_bytes())
    with pytest.raises(EvaluationBlocked, match="SYNTHETIC_FIXTURE_IDENTITY_UNVERIFIED"):
        _local_run(adapter, config, tmp_path / "reports", manifest=copied_manifest)
    assert fake.calls == []

    monkeypatch.setattr("benchmarks.evaluation_authorization._MANIFEST_SHA256", "0" * 64)
    with pytest.raises(EvaluationBlocked, match="SYNTHETIC_MANIFEST_CHECKSUM_MISMATCH"):
        _local_run(adapter, config, tmp_path / "reports-2")
    assert fake.calls == []

    expected_manifest_hash = hashlib.sha256(FIXTURE.read_bytes()).hexdigest()
    monkeypatch.setattr(evaluation_authorization, "_MANIFEST_SHA256", expected_manifest_hash)
    monkeypatch.setitem(
        evaluation_authorization._ARTIFACT_SHA256,
        "synthetic_inputs.json",
        "0" * 64,
    )
    with pytest.raises(EvaluationBlocked, match="SYNTHETIC_INPUTS.JSON_CHECKSUM_MISMATCH"):
        _local_run(adapter, config, tmp_path / "reports-3")
    assert fake.calls == []


def test_non_local_endpoint_and_gemini_arm_are_blocked(tmp_path):
    with pytest.raises(ValueError, match="approved loopback"):
        _build_adapter(endpoint="https://provider.example/api/generate")

    fake = FakeLocalSession()
    adapter, config = _build_adapter(fake)
    gemini_arm = EvaluationArm(
        "GEMINI", config.model_identifier, None, config.model_config_version,
        adapter, config.inference_parameters,
    )
    with pytest.raises(EvaluationBlocked, match="single existing LocalLLMClient"):
        run_local_synthetic_evaluation(
            FIXTURE,
            gemini_arm,
            execution_mode="LOCAL_SYNTHETIC",
            prompt_identifier=config.prompt_identifier,
            prompt_version=config.prompt_version,
            prompt_schema_version=config.output_schema_version,
            request_bound=2,
            timeout_seconds=config.timeout_seconds,
            output_dir=tmp_path,
        )
    assert fake.calls == []


def test_timeout_is_preserved_and_missing_token_counts_remain_unavailable(tmp_path):
    timed_out = FakeLocalSession(error=requests.Timeout("mock timeout"))
    adapter, config = _build_adapter(timed_out)
    run = _local_run(adapter, config, tmp_path / "timeout")
    assert run["results"][0]["failure_classification"] == "PROVIDER_TIMEOUT"
    assert run["results"][0]["failure_code"] == "LOCAL_MODEL_TIMEOUT"
    assert run["results"][0]["provider_invocation"] == "MOCKED_LOCAL_CLIENT"

    no_tokens = FakeLocalSession(_valid_outputs())
    adapter, config = _build_adapter(no_tokens)
    successful = _local_run(adapter, config, tmp_path / "no-token-data")
    first = successful["results"][0]
    assert first["usage"]["input_tokens"] is None
    assert first["usage"]["output_tokens"] is None
    assert first["metrics"]["TOKENS"]["status"] == "UNAVAILABLE"
    assert first["metrics"]["TOKENS"]["value"] is None


@pytest.mark.parametrize("invalid_kind", ["schema", "evidence"])
def test_invalid_schema_or_evidence_is_not_counted_as_success(tmp_path, invalid_kind):
    output = json.loads(_valid_outputs()[0])
    if invalid_kind == "schema":
        output["schema_version"] = "unsupported"
    else:
        output["executive_summary_refs"] = ["S99"]
        output["action_items"][0]["source_refs"] = ["S99"]
    fake = FakeLocalSession([json.dumps(output), _valid_outputs()[1]])
    adapter, config = _build_adapter(fake)

    run = _local_run(adapter, config, tmp_path)

    assert run["results"][0]["status"] == "FAILED"
    assert run["results"][0]["failure_classification"] in {
        "SCHEMA_INVALID", "EVIDENCE_REFERENCE_INVALID", "SUMMARY_CONTRACT_INVALID"
    }


def test_guardrail_rejection_prevents_mocked_provider_invocation(tmp_path, monkeypatch):
    from app.services.prompt_guardrail import failed_assessment

    monkeypatch.setattr(
        "benchmarks.local_llm_evaluation_adapter.assess_prompt_injection",
        lambda evidence: failed_assessment(),
    )
    fake = FakeLocalSession(_valid_outputs())
    adapter, config = _build_adapter(fake)

    run = _local_run(adapter, config, tmp_path)

    assert run["results"][0]["failure_classification"] == "SECURITY_REJECTION"
    assert run["results"][0]["provider_invocation"] == "NOT_INVOKED"
    assert fake.calls == []


def test_local_transport_disables_proxies_and_rejects_redirects_before_following():
    response = Mock()
    response.status_code = 307
    response.history = []
    session = Mock()
    session.trust_env = True
    session.proxies = {"http": "http://proxy.invalid:8080"}
    session.post.return_value = response
    client = LocalLLMClient(
        endpoint=APPROVED_LOCAL_ENDPOINT,
        model=MODEL,
        timeout_seconds=30,
        connect_timeout_seconds=3,
        session=session,
        require_loopback=True,
    )

    with pytest.raises(LocalLLMError) as error:
        client.generate("synthetic", SYSTEM_PROMPT, 0.1, 128, ["S1"])

    assert error.value.code == "LOCAL_MODEL_REDIRECT_BLOCKED"
    assert session.trust_env is False
    assert session.proxies == {}
    assert session.post.call_args.kwargs["allow_redirects"] is False
    response.json.assert_not_called()


def test_remote_endpoint_is_rejected_before_transport():
    session = Mock()
    client = LocalLLMClient(
        endpoint="http://example.com:11434/api/generate",
        model=MODEL,
        session=session,
        require_loopback=True,
    )
    with pytest.raises(LocalLLMError) as error:
        client.generate("synthetic", SYSTEM_PROMPT, 0.1, 128)
    assert error.value.code == "LOCAL_MODEL_ENDPOINT_INVALID"
    session.post.assert_not_called()
