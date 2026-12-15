import hashlib
import json
from pathlib import Path

import pytest

from benchmarks.full_pipeline_executor import (
    ApiResponse,
    ExecutorConfig,
    FullPipelineExecutor,
    RequestsApplicationTransport,
    TransportFailure,
)


MEETING_ID = "22222222-2222-4222-8222-222222222222"
MEDIA_ID = "11111111-1111-4111-8111-111111111111"
JOB_ID = "33333333-3333-4333-8333-333333333333"
MEDIA_BYTES = b"synthetic video fixture bytes only"


def _dataset(root: Path):
    media_dir = root / "media"
    media_dir.mkdir(parents=True)
    (media_dir / "fixture.mp4").write_bytes(MEDIA_BYTES)
    input_data = {
        "media_artifact": "media/fixture.mp4",
        "media_sha256": "sha256:" + hashlib.sha256(MEDIA_BYTES).hexdigest(),
    }
    (root / "inputs.json").write_text(
        json.dumps({"samples": {"VID-SYN-001": input_data}}), encoding="utf-8"
    )
    manifest = {
        "manifest_schema": "smartrec.evaluation.dataset.v1",
        "dataset_id": "synthetic.api-executor",
        "dataset_version": "fixture-1",
        "description": "Temporary synthetic executor fixture.",
        "samples": [{
            "sample_id": "VID-SYN-001",
            "input_type": "VIDEO_MEDIA",
            "input_artifact": "inputs.json#VID-SYN-001",
            "source_provenance": "SYNTHETIC_TEST_FIXTURE",
            "annotation_status": "NONE",
            "data_usage_permission": "SYNTHETIC_FIXTURE",
            "external_provider_approved": False,
            "metrics": [],
        }],
    }
    path = root / "manifest.json"
    path.write_text(json.dumps(manifest), encoding="utf-8")
    return path


class FakeCredentials:
    is_mock = True

    def login_credentials(self):
        return {"email": "fixture@example.com", "passWord": "synthetic-only"}


class FakeTransport:
    is_mock = True

    def __init__(self, scripted=None):
        self.scripted = list(scripted or [])
        self.calls = []

    def request(self, method, path, **kwargs):
        self.calls.append((method, path, kwargs))
        if not self.scripted:
            raise AssertionError(f"unexpected request {method} {path}")
        response = self.scripted.pop(0)
        if isinstance(response, Exception):
            raise response
        return response

    def upload_presigned_url(self, upload_url, upload_path, **kwargs):
        # Keep signed URLs out of mock call history and generated artifacts.
        self.calls.append(("PUT", "<redacted-presigned-url>", {
            "upload_path": upload_path,
            **kwargs,
        }))
        if not self.scripted:
            raise AssertionError("unexpected presigned upload")
        response = self.scripted.pop(0)
        if isinstance(response, Exception):
            raise response
        return response


def _responses():
    return [
        ApiResponse(200, {"accessToken": "mock-token-must-not-be-written"}),
        ApiResponse(200, {"exists": False, "possibleDuplicate": False, "requireFullChecksum": False}),
        ApiResponse(200, {
            "objectKey": "tmp/wp06c4/fixture.mp4",
            "uploadUrl": "https://storage-test.invalid/upload?signature=secret-fixture",
            "expiresIn": 300,
        }),
        ApiResponse(200, {}),
        ApiResponse(200, {
            "id": MEDIA_ID, "meetingId": MEETING_ID,
            "object_key": "media/fixture-confirmed.mp4",
        }),
        ApiResponse(200, {"id": JOB_ID, "meetingId": MEETING_ID, "status": "QUEUED"}),
        ApiResponse(200, {"id": JOB_ID, "meetingId": MEETING_ID, "status": "COMPLETED"}),
        ApiResponse(200, {
            "meetingId": MEETING_ID,
            "jobId": JOB_ID,
            "jobStatus": "COMPLETED",
            "transcripts": [{"textContent": "synthetic private transcript"}],
            "summary": {"executiveSummary": "synthetic private summary"},
            "actionItems": [],
            "llmStatus": "SUCCESS",
            "llmProvider": "LOCAL",
            "resultInventory": {
                "summaryPresent": True,
                "transcriptCount": 1,
                "actionItemCount": 0,
            },
            "configurationPins": {
                "promptVersion": "prompt-v3",
                "modelConfigVersion": "model-config-v2",
                "modelIdentifier": "local-model-test",
            },
            "stageOutcomes": [
                {"stage": "FFMPEG", "status": "SUCCESS", "retryCount": 0},
                {"stage": "WEBRTC", "status": "SUCCESS", "retryCount": 0},
                {"stage": "PYANNOTE", "status": "SUCCESS", "retryCount": 1},
                {"stage": "OUTPUT", "status": "SUCCESS", "retryCount": 0},
                {"stage": [], "status": []},
            ],
            "providerOutcomes": [{
                "taskType": "SUMMARY",
                "provider": "LOCAL",
                "modelName": "local-model-test",
                "modelVersion": "weights-v1",
                "promptVersion": "prompt-v3",
                "modelConfigVersion": "model-config-v2",
                "status": "success",
                "fallbackUsed": False,
            }, {"taskType": "UNKNOWN", "provider": [], "status": []}],
        }),
    ]


def _config(output_dir: Path, **overrides):
    values = {
        "mode": "MOCK",
        "backend_base_url": "https://backend-test.invalid/api/v1",
        "output_dir": output_dir,
        "max_poll_attempts": 3,
        "poll_interval_seconds": 0,
    }
    values.update(overrides)
    return ExecutorConfig(**values)


def test_dry_run_is_default_and_never_calls_injected_transport(tmp_path):
    manifest = _dataset(tmp_path)
    transport = FakeTransport(_responses())

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, ExecutorConfig(output_dir=tmp_path / "dry-run")
    )

    assert outcome.status == "DRY_RUN_NO_NETWORK"
    assert outcome.transport_request_count == 0
    assert transport.calls == []


def test_mock_path_uses_canonical_api_sequence_and_existing_reports(tmp_path):
    manifest = _dataset(tmp_path)
    transport = FakeTransport(_responses())
    output_dir = tmp_path / "results"

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(output_dir)
    )

    assert outcome.status == "MOCK_EXECUTION"
    assert outcome.transport_request_count == 8
    assert [path for _, path, _ in transport.calls] == [
        "/api/auth/login",
        "/upload/check-duplicate",
        "/upload/presign",
        "<redacted-presigned-url>",
        "/upload/complete",
        f"/meetings/{MEETING_ID}/process",
        f"/jobs/{JOB_ID}",
        f"/meetings/{MEETING_ID}/jobs/{JOB_ID}/results",
    ]
    assert transport.calls[0][2]["json_body"] == {
        "email": "fixture@example.com", "passWord": "synthetic-only",
    }
    assert transport.calls[2][2]["json_body"] == {
        "fileName": "fixture.mp4",
        "fileSize": len(MEDIA_BYTES),
        "mimeType": "video/mp4",
        "title": "Synthetic benchmark VID-SYN-001",
    }
    assert transport.calls[3][0] == "PUT"
    assert transport.calls[3][2]["content_type"] == "video/mp4"
    assert "Authorization" not in transport.calls[0][2]["headers"]
    assert all(
        call[2]["headers"].get("Authorization") == "Bearer mock-token-must-not-be-written"
        for call in transport.calls[1:]
        if call[0] != "PUT"
    )
    assert outcome.artifact.results[0].outcome == "UNKNOWN"
    assert outcome.artifact.results[0].failure_code == "AI_PIPELINE_STAGE_OUTCOMES_NOT_EXPOSED_BY_API"
    assert outcome.artifact.results[0].result_components == ["TRANSCRIPTS", "SUMMARY", "ACTION_ITEMS"]
    assert outcome.artifact.results[0].persisted_result_inventory.model_dump() == {
        "summary_present": True, "transcript_count": 1, "action_item_count": 0,
    }
    assert outcome.artifact.results[0].job_configuration.model_identifier == "local-model-test"
    assert outcome.artifact.results[0].backend_stage_outcomes[2].retry_count == 1
    assert outcome.artifact.results[0].provider_outcomes[0].provider == "LOCAL"
    assert outcome.artifact.results[0].provider_outcomes[1].provider is None
    assert all(stage.outcome == "UNKNOWN" for stage in outcome.artifact.results[0].stages)
    assert outcome.artifact.provenance_status == "UNAVAILABLE"
    assert outcome.artifact.results[0].job_id == JOB_ID
    assert len(outcome.artifact.created_resources) == 5
    assert [resource.resource_type for resource in outcome.artifact.created_resources] == [
        "PENDING_UPLOAD", "OBJECT", "MEDIA_FILE", "MEETING", "JOB",
    ]
    assert outcome.artifact.created_resources[0].state == "CONFIRMED"
    assert len(outcome.report_paths) == 3
    report_json = next(path for path in outcome.report_paths if path.suffix == ".json")
    report = json.loads(report_json.read_text(encoding="utf-8"))
    assert report["report_status"] == "MOCK_EXECUTION"
    assert report["run"]["report_kind"] == "FULL_PIPELINE"
    assert "synthetic private transcript" not in report_json.read_text(encoding="utf-8")
    assert "mock-token-must-not-be-written" not in report_json.read_text(encoding="utf-8")
    assert "signature=secret-fixture" not in report_json.read_text(encoding="utf-8")
    assert "synthetic private summary" not in outcome.result_artifact_path.read_text(encoding="utf-8")


def test_duplicate_media_is_not_uploaded_or_reprocessed(tmp_path):
    manifest = _dataset(tmp_path)
    transport = FakeTransport([
        ApiResponse(200, {"accessToken": "mock-token"}),
        ApiResponse(200, {"exists": True, "possibleDuplicate": True, "requireFullChecksum": False}),
    ])

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "duplicate")
    )

    assert outcome.artifact.results[0].outcome == "SKIPPED"
    assert outcome.artifact.results[0].skip_reason == "EXACT_DUPLICATE_NOT_REPROCESSED"
    assert [path for _, path, _ in transport.calls] == ["/api/auth/login", "/upload/check-duplicate"]
    assert outcome.artifact.created_resources == []


def test_ambiguous_upload_is_not_retried_and_is_in_resource_inventory(tmp_path):
    manifest = _dataset(tmp_path)
    transport = FakeTransport([
        ApiResponse(200, {"accessToken": "mock-token"}),
        ApiResponse(200, {"exists": False, "possibleDuplicate": False, "requireFullChecksum": False}),
        ApiResponse(200, {
            "objectKey": "tmp/wp06c4/fixture.mp4",
            "uploadUrl": "https://storage-test.invalid/upload?signature=secret-fixture",
            "expiresIn": 300,
        }),
        TransportFailure("socket timeout", ambiguous=True),
    ])

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "ambiguous")
    )

    assert outcome.artifact.results[0].outcome == "UNKNOWN"
    assert outcome.artifact.results[0].failure_code == "AMBIGUOUS_MUTATION_OUTCOME"
    assert [path for _, path, _ in transport.calls] == [
        "/api/auth/login", "/upload/check-duplicate", "/upload/presign", "<redacted-presigned-url>",
    ]
    assert outcome.artifact.created_resources[0].state == "OUTCOME_UNKNOWN"
    assert outcome.artifact.created_resources[0].resource_id == "tmp/wp06c4/fixture.mp4"


def test_ambiguous_upload_completion_keeps_pending_resource_for_manual_review(tmp_path):
    manifest = _dataset(tmp_path)
    transport = FakeTransport([
        ApiResponse(200, {"accessToken": "mock-token"}),
        ApiResponse(200, {"exists": False, "possibleDuplicate": False, "requireFullChecksum": False}),
        ApiResponse(200, {
            "objectKey": "tmp/wp06c4/fixture.mp4",
            "uploadUrl": "https://storage-test.invalid/upload?signature=secret-fixture",
            "expiresIn": 300,
        }),
        ApiResponse(200, {}),
        TransportFailure("completion timeout", ambiguous=True),
    ])

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "ambiguous-complete")
    )

    assert outcome.artifact.results[0].outcome == "UNKNOWN"
    assert outcome.artifact.results[0].failure_code == "AMBIGUOUS_MUTATION_OUTCOME"
    assert outcome.artifact.created_resources[0].resource_type == "PENDING_UPLOAD"
    assert outcome.artifact.created_resources[0].state == "OUTCOME_UNKNOWN"
    assert [path for _, path, _ in transport.calls] == [
        "/api/auth/login", "/upload/check-duplicate", "/upload/presign",
        "<redacted-presigned-url>", "/upload/complete",
    ]


def test_job_timeout_is_bounded_and_missing_progress_is_not_completion(tmp_path):
    manifest = _dataset(tmp_path)
    transport = FakeTransport([
        ApiResponse(200, {"accessToken": "mock-token"}),
        ApiResponse(200, {"exists": False, "possibleDuplicate": False, "requireFullChecksum": False}),
        ApiResponse(200, {
            "objectKey": "tmp/wp06c4/fixture.mp4",
            "uploadUrl": "https://storage-test.invalid/upload?signature=secret-fixture",
            "expiresIn": 300,
        }),
        ApiResponse(200, {}),
        ApiResponse(200, {"id": MEDIA_ID, "meetingId": MEETING_ID}),
        ApiResponse(200, {"id": JOB_ID, "meetingId": MEETING_ID, "status": "QUEUED"}),
        ApiResponse(200, {"id": JOB_ID, "meetingId": MEETING_ID, "status": "RUNNING"}),
        ApiResponse(200, {"id": JOB_ID, "meetingId": MEETING_ID, "status": "PROCESSING"}),
    ])

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "poll-timeout", max_poll_attempts=2)
    )

    assert outcome.artifact.results[0].outcome == "TIMEOUT"
    assert outcome.artifact.results[0].failure_code == "JOB_POLLING_LIMIT_REACHED"
    assert len(transport.calls) == 8


def test_failed_job_keeps_terminal_outcome_and_safe_partial_provenance(tmp_path):
    manifest = _dataset(tmp_path)
    responses = _responses()[:7]
    responses[-1] = ApiResponse(200, {
        "id": JOB_ID,
        "meetingId": MEETING_ID,
        "status": "FAILED",
        "errorCode": "TRANSCRIPTION_FAILED",
        "errorMessage": "sensitive detail must not be persisted",
    })
    responses.append(ApiResponse(200, {
        "meetingId": MEETING_ID,
        "jobId": JOB_ID,
        "jobStatus": "FAILED",
        "transcripts": [],
        "summary": None,
        "actionItems": [],
        "resultInventory": {"summaryPresent": False, "transcriptCount": 0, "actionItemCount": 0},
        "configurationPins": {"promptVersion": "prompt-v1", "modelConfigVersion": None,
                               "modelIdentifier": "local-model-test"},
        "stageOutcomes": [
            {"stage": "FFMPEG", "status": "SUCCESS", "retryCount": 0},
            {"stage": "WEBRTC", "status": "FAILED", "retryCount": 2, "errorCode": "ASR_STAGE_FAILED",
             "errorMessage": "sensitive stage detail must not be persisted"},
        ],
        "providerOutcomes": [{"taskType": "SUMMARY", "provider": "GEMINI", "modelName": "gemini-test",
                               "status": "failed", "errorCode": "GEMINI_TIMEOUT_OR_CONNECTION_FAILURE",
                               "fallbackUsed": False}],
    }))
    transport = FakeTransport(responses)

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "failed-job")
    )

    sample = outcome.artifact.results[0]
    assert sample.outcome == "FAILED"
    assert sample.failure_code == "TRANSCRIPTION_FAILED"
    assert sample.observed_job_status == "FAILED"
    assert transport.calls[-1][1] == f"/meetings/{MEETING_ID}/jobs/{JOB_ID}/results"
    assert sample.persisted_result_inventory.summary_present is False
    assert sample.backend_stage_outcomes[1].status == "FAILED"
    assert sample.provider_outcomes[0].provider == "GEMINI"
    assert "sensitive detail" not in outcome.result_artifact_path.read_text(encoding="utf-8")
    assert "sensitive stage detail" not in outcome.result_artifact_path.read_text(encoding="utf-8")


def test_upload_http_failure_is_not_retried_and_does_not_start_a_job(tmp_path):
    manifest = _dataset(tmp_path)
    transport = FakeTransport([
        ApiResponse(200, {"accessToken": "mock-token"}),
        ApiResponse(200, {"exists": False, "possibleDuplicate": False, "requireFullChecksum": False}),
        ApiResponse(200, {
            "objectKey": "tmp/wp06c4/fixture.mp4",
            "uploadUrl": "https://storage-test.invalid/upload?signature=secret-fixture",
            "expiresIn": 300,
        }),
        ApiResponse(413, {"error": "must not be persisted"}),
    ])

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "upload-failed")
    )

    assert outcome.artifact.results[0].outcome == "FAILED"
    assert outcome.artifact.results[0].failure_code == "PRESIGNED_UPLOAD_HTTP_413"
    assert len(transport.calls) == 4
    assert not any(path.endswith("/process") for _, path, _ in transport.calls)
    assert "must not be persisted" not in outcome.result_artifact_path.read_text(encoding="utf-8")


def test_real_mode_blocks_before_credentials_or_network_even_if_manifest_claims_approval(tmp_path):
    manifest = _dataset(tmp_path)
    manifest_body = json.loads(manifest.read_text(encoding="utf-8"))
    manifest_body["samples"][0]["data_usage_permission"] = "APPROVED_INTERNAL"
    manifest_body["samples"][0]["source_provenance"] = "OWNER_APPROVED"
    manifest.write_text(json.dumps(manifest_body), encoding="utf-8")
    transport = FakeTransport(_responses())
    credentials = FakeCredentials()
    config = _config(
        tmp_path / "blocked-real",
        mode="REAL",
        provider_endpoint="https://provider-test.invalid",
        backend_base_url="https://backend-test.invalid/api/v1",
    )

    outcome = FullPipelineExecutor(transport=transport, credential_provider=credentials).run(manifest, config)

    assert outcome.status == "BLOCKED"
    assert "TRUSTED_APPROVAL_VERIFIER_UNAVAILABLE" in outcome.blockers
    assert "APPLICATION_TARGET_APPROVAL_UNVERIFIED" in outcome.blockers
    assert outcome.transport_request_count == 0
    assert transport.calls == []


def test_result_relationship_mismatch_stays_unknown_and_records_no_transcript_text(tmp_path):
    manifest = _dataset(tmp_path)
    responses = _responses()
    responses[-1] = ApiResponse(200, {
        "meetingId": "44444444-4444-4444-8444-444444444444",
        "jobId": JOB_ID,
        "jobStatus": "COMPLETED",
        "transcripts": [{"textContent": "sensitive result"}],
    })
    transport = FakeTransport(responses)

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "relationship-mismatch")
    )

    sample = outcome.artifact.results[0]
    assert sample.outcome == "UNKNOWN"
    assert sample.failure_code == "RESULT_MEETING_JOB_RELATIONSHIP_MISMATCH"
    assert "sensitive result" not in outcome.result_artifact_path.read_text(encoding="utf-8")


def test_mock_rejects_invalid_backend_target_before_transport_call(tmp_path):
    manifest = _dataset(tmp_path)
    transport = FakeTransport(_responses())

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "invalid-target", backend_base_url="https://prod.smartrec.invalid/api/v1")
    )

    assert outcome.status == "BLOCKED"
    assert outcome.blockers == ("BACKEND_TARGET_INVALID",)
    assert transport.calls == []


def test_non_synthetic_manifest_is_rejected_before_login(tmp_path):
    manifest = _dataset(tmp_path)
    body = json.loads(manifest.read_text(encoding="utf-8"))
    body["samples"][0]["data_usage_permission"] = "APPROVED_INTERNAL"
    body["samples"][0]["source_provenance"] = "APPROVED_INTERNAL_DATA"
    manifest.write_text(json.dumps(body), encoding="utf-8")
    transport = FakeTransport(_responses())

    outcome = FullPipelineExecutor(transport=transport, credential_provider=FakeCredentials()).run(
        manifest, _config(tmp_path / "not-synthetic")
    )

    assert outcome.status == "BLOCKED"
    assert outcome.blockers == ("MOCK_MODE_REQUIRES_SYNTHETIC_FIXTURE_DATA",)
    assert transport.calls == []


def test_requests_transport_disables_proxy_environment_and_redirect_following(monkeypatch):
    transport = RequestsApplicationTransport("https://backend-test.invalid/api/v1")
    assert transport._session.trust_env is False
    assert transport._session.proxies == {}
    captured = {}

    class RedirectResponse:
        status_code = 302

        def close(self):
            captured["closed"] = True

    def fake_request(*args, **kwargs):
        captured["args"] = args
        captured["kwargs"] = kwargs
        return RedirectResponse()

    monkeypatch.setattr(transport._session, "request", fake_request)
    with pytest.raises(TransportFailure, match="REDIRECT_REJECTED"):
        transport.request(
            "GET", "/jobs/" + JOB_ID,
            headers={}, json_body=None, upload_path=None, form_fields=None,
            timeout_seconds=3,
        )

    assert captured["kwargs"]["allow_redirects"] is False
    assert captured["kwargs"]["stream"] is True
    assert captured["closed"] is True


def test_presigned_upload_requires_allowlisted_https_origin(tmp_path, monkeypatch):
    transport = RequestsApplicationTransport(
        "https://backend-test.invalid/api/v1",
        allowed_upload_origins=("https://storage-test.invalid",),
    )
    media = tmp_path / "fixture.mp4"
    media.write_bytes(MEDIA_BYTES)
    captured = {}

    class EmptySuccessResponse:
        status_code = 204
        headers = {}

        def iter_content(self, chunk_size):
            return iter(())

        def close(self):
            captured["closed"] = True

    def fake_request(*args, **kwargs):
        captured["args"] = args
        captured["kwargs"] = kwargs
        return EmptySuccessResponse()

    monkeypatch.setattr(transport._session, "request", fake_request)
    uploaded = transport.upload_presigned_url(
        "https://storage-test.invalid/upload?signature=secret-fixture",
        media,
        content_type="video/mp4",
        timeout_seconds=3,
    )

    assert uploaded.status_code == 204
    assert captured["args"][0] == "PUT"
    assert captured["kwargs"]["allow_redirects"] is False
    assert captured["kwargs"]["stream"] is True
    assert captured["kwargs"]["headers"] == {"Content-Type": "video/mp4"}
    assert transport._session.trust_env is False
    assert captured["closed"] is True

    with pytest.raises(TransportFailure, match="PRESIGNED_UPLOAD_TARGET_NOT_ALLOWLISTED"):
        transport.upload_presigned_url(
            "https://other-test.invalid/upload?signature=secret-fixture",
            media,
            content_type="video/mp4",
            timeout_seconds=3,
        )
