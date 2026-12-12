import logging
from unittest.mock import Mock

import pytest
import requests

from app.core.config import settings
from app.schemas.meeting_summary import MeetingSummary
from app.services.local_llm_client import LocalLLMClient, LocalLLMError


ENDPOINT = "http://ollama.internal:11434/api/generate"
MODEL = "qwen2.5:3b-instruct-q4_K_M"


def _client(**overrides):
    return LocalLLMClient(
        endpoint=overrides.get("endpoint", ENDPOINT),
        model=overrides.get("model", MODEL),
        timeout_seconds=overrides.get("timeout_seconds", 120),
        connect_timeout_seconds=overrides.get("connect_timeout_seconds", 5),
    )


def _response(body):
    response = Mock()
    response.raise_for_status.return_value = None
    response.json.return_value = body
    return response


def test_posts_ollama_payload_and_returns_token_metadata(monkeypatch, caplog):
    caplog.set_level(logging.INFO, logger="smartrec.local_llm")
    post = Mock(return_value=_response({
        "response": '{"executive_summary":"grounded"}',
        "prompt_eval_count": 21,
        "eval_count": 13,
    }))
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    result = _client().generate("transcript prompt", "system rules", 0.1, 2048)

    post.assert_called_once_with(
        ENDPOINT,
        json={
            "model": MODEL,
            "prompt": "transcript prompt",
            "system": "system rules",
            "format": MeetingSummary.model_json_schema(),
            "stream": False,
            "keep_alive": 0,
            "options": {"temperature": 0.1, "num_predict": 2048},
        },
        headers={"Content-Type": "application/json"},
        timeout=(5, 120),
    )
    assert result["model_identifier"] == MODEL
    assert result["input_tokens"] == 21
    assert result["output_tokens"] == 13
    assert result["total_tokens"] == 34
    assert result["token_source"] == "ollama_metadata"
    assert "metric_event name=ai_inference_request" in caplog.text
    assert "outcome=success" in caplog.text
    assert "provider=ollama task=meeting_summary" in caplog.text
    assert "input_tokens=21 output_tokens=13 token_metadata=available" in caplog.text
    assert "transcript prompt" not in caplog.text
    assert MODEL not in caplog.text


def test_missing_model_is_rejected_before_http_request(monkeypatch):
    monkeypatch.setattr(settings, "local_llm_model", None)
    post = Mock()
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    with pytest.raises(LocalLLMError) as error:
        LocalLLMClient(endpoint=ENDPOINT).generate("prompt", "system", 0.1, 100)

    assert error.value.code == "LOCAL_MODEL_CONFIGURATION_INVALID"
    post.assert_not_called()


@pytest.mark.parametrize(
    ("status_code", "expected_code"),
    [(400, "LOCAL_MODEL_REQUEST_REJECTED"), (503, "LOCAL_MODEL_UNAVAILABLE")],
)
def test_http_errors_are_classified_without_logging_response_content(
    monkeypatch, caplog, status_code, expected_code
):
    response = _response({})
    response.raise_for_status.side_effect = requests.HTTPError(
        "sensitive prompt and response content",
        response=Mock(status_code=status_code),
    )
    monkeypatch.setattr("app.services.local_llm_client.requests.post", Mock(return_value=response))

    with caplog.at_level(logging.INFO), pytest.raises(LocalLLMError) as error:
        _client().generate("sensitive prompt", "private system prompt", 0.1, 100)

    assert error.value.code == expected_code
    assert "sensitive prompt" not in caplog.text
    assert "private system prompt" not in caplog.text
    assert "response content" not in caplog.text
    error_category = "request_rejected" if status_code == 400 else "provider_unavailable"
    assert f"metric_event name=ai_inference_request" in caplog.text
    assert f"outcome=failure error_category={error_category}" in caplog.text


def test_timeout_is_bounded_and_does_not_log_prompt_or_secret(monkeypatch, caplog):
    post = Mock(side_effect=requests.Timeout("private prompt and token"))
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    with caplog.at_level(logging.INFO), pytest.raises(LocalLLMError) as error:
        _client().generate("private prompt", "private system prompt", 0.1, 100)

    assert error.value.code == "LOCAL_MODEL_TIMEOUT"
    assert "private prompt" not in caplog.text
    assert "private prompt and token" not in caplog.text
    assert "outcome=timeout error_category=timeout" in caplog.text


def test_missing_token_metadata_stays_unavailable_in_telemetry(monkeypatch, caplog):
    caplog.set_level(logging.INFO, logger="smartrec.local_llm")
    post = Mock(return_value=_response({"response": '{"executive_summary":"grounded"}'}))
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    result = _client().generate("private evidence", "system", 0.1, 100)

    assert result["input_tokens"] is None
    assert result["output_tokens"] is None
    assert result["total_tokens"] is None
    assert "input_tokens=None output_tokens=None token_metadata=unavailable" in caplog.text
    assert "private evidence" not in caplog.text


@pytest.mark.parametrize(
    "model",
    [
        "qwen2.5:3b",
        "qwen2.5:7b",
        "qwen2.5:3b-instruct-q4_K_M",
        "qwen2.5:7b-instruct-q4_K_M",
        "qwen2.5:7b-instruct-q8_0",
        "qwen2.5:7b-instruct-fp16",
    ],
)
def test_supported_qwen_identifiers_are_preserved_in_request_and_metadata(monkeypatch, model):
    post = Mock(return_value=_response({"response": "result", "prompt_eval_count": 2, "eval_count": 3}))
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    result = _client(model=model).generate("prompt", "system", 0.1, 100)

    assert post.call_args.kwargs["json"]["model"] == model
    assert result["model_identifier"] == model


def test_configured_7b_model_is_selected_without_rewriting(monkeypatch):
    configured_model = "qwen2.5:7b-instruct-q8_0"
    monkeypatch.setattr(settings, "local_llm_model", configured_model)
    post = Mock(return_value=_response({"response": "result"}))
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    result = LocalLLMClient(endpoint=ENDPOINT).generate("prompt", "system", 0.1, 100)

    assert post.call_args.kwargs["json"]["model"] == configured_model
    assert result["model_identifier"] == configured_model


@pytest.mark.parametrize(
    "model",
    [
        None,
        7,
        "",
        "   ",
        " qwen2.5:7b",
        "qwen2.5:7b ",
        "llama3:8b",
        "qwen2.5:14b",
        "qwen2.5:70b",
        "qwen2.5:17b",
        "qwen2.5:3b7b",
        "qwen2.5:7b:latest",
        "qwen2.5:7b-instruct-",
    ],
)
def test_invalid_model_identifiers_are_rejected_before_http_request(monkeypatch, model):
    post = Mock()
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)
    client = _client()
    # Set the field directly so None tests the validator boundary rather than
    # the constructor's documented settings fallback.
    client.model = model

    with pytest.raises(LocalLLMError) as error:
        client.generate("prompt", "system", 0.1, 100)

    assert error.value.code == "LOCAL_MODEL_CONFIGURATION_INVALID"
    post.assert_not_called()


@pytest.mark.parametrize(
    ("body", "expected_code"),
    [
        ({"response": ""}, "LOCAL_MODEL_INVALID_RESPONSE"),
        ({"response": "   "}, "LOCAL_MODEL_INVALID_RESPONSE"),
        (None, "LOCAL_MODEL_UNAVAILABLE"),
    ],
)
def test_empty_or_invalid_response_is_rejected(monkeypatch, body, expected_code):
    monkeypatch.setattr(
        "app.services.local_llm_client.requests.post",
        Mock(return_value=_response(body)),
    )

    with pytest.raises(LocalLLMError) as error:
        _client().generate("prompt", "system", 0.1, 100)

    assert error.value.code == expected_code


def test_invalid_json_response_is_rejected(monkeypatch):
    response = requests.Response()
    response.status_code = 200
    response._content = b"not-json"
    monkeypatch.setattr(
        "app.services.local_llm_client.requests.post",
        Mock(return_value=response),
    )

    with pytest.raises(LocalLLMError) as error:
        _client().generate("prompt", "system", 0.1, 100)

    assert error.value.code == "LOCAL_MODEL_INVALID_RESPONSE"


def test_invalid_endpoint_and_non_positive_timeout_are_rejected(monkeypatch):
    post = Mock()
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    for client, expected_code in (
        (_client(endpoint="http://ollama.internal/api/not-generate"), "LOCAL_MODEL_ENDPOINT_INVALID"),
        (_client(endpoint=ENDPOINT + "/"), "LOCAL_MODEL_ENDPOINT_INVALID"),
        (_client(timeout_seconds=0), "LOCAL_MODEL_CONFIGURATION_INVALID"),
    ):
        with pytest.raises(LocalLLMError) as error:
            client.generate("prompt", "system", 0.1, 100)
        assert error.value.code == expected_code

    post.assert_not_called()


def test_missing_token_counts_remain_null(monkeypatch):
    monkeypatch.setattr(
        "app.services.local_llm_client.requests.post",
        Mock(return_value=_response({"response": "result", "prompt_eval_count": True, "eval_count": -1})),
    )

    result = _client().generate("prompt", "system", 0.1, 100)

    assert result["input_tokens"] is None
    assert result["output_tokens"] is None
    assert result["total_tokens"] is None
    assert result["token_source"] == "unavailable"


def test_structured_output_uses_existing_summary_schema_and_reports_done_reason(monkeypatch):
    post = Mock(return_value=_response({
        "response": "{}",
        "prompt_eval_count": 12,
        "eval_count": 4,
        "done_reason": "stop",
    }))
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    result = _client().generate("prompt", "system", 0.1, 100)

    assert post.call_args.kwargs["json"]["format"]["properties"].keys() == {
        "schema_version", "executive_summary", "executive_summary_refs",
        "key_points", "decisions", "action_items", "open_issues", "next_steps", "conflicts",
    }
    assert result["done_reason"] == "stop"
    assert result["input_tokens"] == 12
    assert result["output_tokens"] == 4


def test_structured_output_schema_includes_verified_reference_constraints(monkeypatch):
    post = Mock(return_value=_response({"response": "{}"}))
    monkeypatch.setattr("app.services.local_llm_client.requests.post", post)

    _client().generate(
        "prompt", "system", 0.1, 100, allowed_source_refs=["S1"]
    )
    schema = post.call_args.kwargs["json"]["format"]

    assert schema["properties"]["executive_summary"]["type"] == "string"
    assert schema["properties"]["executive_summary_refs"]["minItems"] == 1
    assert schema["properties"]["executive_summary_refs"]["items"]["enum"] == [
        "S1"
    ]
    assert schema["$defs"]["EvidenceItem"]["properties"]["source_refs"]["items"]["enum"] == [
        "S1"
    ]
