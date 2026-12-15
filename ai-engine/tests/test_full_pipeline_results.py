import hashlib
import json
from pathlib import Path

import pytest

from benchmarks.full_pipeline_results import ingest_full_pipeline_results


def _sha(value):
    return "sha256:" + hashlib.sha256(value.encode()).hexdigest()


def _fixture(tmp_path):
    media_path = tmp_path / "media" / "fixture.mp4"
    media_path.parent.mkdir(parents=True, exist_ok=True)
    media_path.write_bytes(b"synthetic fixture bytes")
    input_data = {"media_artifact": "media/fixture.mp4", "media_sha256": _sha("synthetic fixture bytes")}
    inputs = {"samples": {"VID-SYN-001": input_data}}
    (tmp_path / "inputs.json").write_text(json.dumps(inputs), encoding="utf-8")
    manifest = {
        "manifest_schema": "smartrec.evaluation.dataset.v1",
        "dataset_id": "synthetic.full-pipeline",
        "dataset_version": "fixture-1",
        "description": "Synthetic contract fixture only.",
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
    manifest_path = tmp_path / "manifest.json"
    manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
    stage_names = [
        "MEDIA_PREPROCESSING", "ASR", "DIARIZATION", "OCR", "CONTEXT_PREPARATION",
        "LLM", "STRUCTURED_VALIDATION", "ARTIFACT_PUBLICATION",
    ]
    results = {
        "result_schema": "smartrec.evaluation.full-pipeline-result.v1",
        "run_id": "synthetic-run-001",
        "dataset_id": "synthetic.full-pipeline",
        "dataset_version": "fixture-1",
        "execution_mode": "MOCK_FIXTURE",
        "runtime_environment": "TEST_FIXTURE",
        "provider": "LOCAL",
        "model_identifier": "qwen2.5:7b-instruct-q4_K_M",
        "model_version": None,
        "model_weight_sha256": None,
        "model_config_version": "synthetic-config-1",
        "source_revision": "a" * 40,
        "pipeline_version": "fixture-pipeline-1",
        "model_config_fingerprint": _sha("model fixture"),
        "prompt_identifier": "meeting-summary",
        "prompt_version": "synthetic-prompt-1",
        "prompt_release_fingerprint": _sha("prompt fixture"),
        "schema_version": "smartrec.ai.meeting-summary.v1",
        "results": [{
            "sample_id": "VID-SYN-001",
            "input_fingerprint": _sha(json.dumps(input_data, ensure_ascii=False, sort_keys=True, separators=(",", ":"))),
            "outcome": "SUCCESS",
            "pipeline_version": "fixture-pipeline-1",
            "stages": [{"stage": name, "outcome": "SUCCESS", "duration_ms": 1} for name in stage_names],
            "artifacts": [],
        }],
    }
    result_path = tmp_path / "result.json"
    result_path.write_text(json.dumps(results), encoding="utf-8")
    return manifest_path, result_path, results


def test_ingestion_validates_synthetic_full_pipeline_result_contract(tmp_path):
    manifest_path, result_path, _ = _fixture(tmp_path)
    result = ingest_full_pipeline_results(manifest_path, result_path)

    assert result.execution_mode == "MOCK_FIXTURE"
    assert result.runtime_environment == "TEST_FIXTURE"
    assert len(result.results) == 1


def test_ingestion_rejects_dropped_samples_and_wrong_input_fingerprint(tmp_path):
    manifest_path, result_path, data = _fixture(tmp_path)
    data["results"] = []
    result_path.write_text(json.dumps(data), encoding="utf-8")
    with pytest.raises(ValueError, match="results|every manifest sample"):
        ingest_full_pipeline_results(manifest_path, result_path)

    second = tmp_path / "second"
    second.mkdir()
    manifest_path, result_path, data = _fixture(second)
    data["results"][0]["input_fingerprint"] = _sha("different media")
    result_path.write_text(json.dumps(data), encoding="utf-8")
    with pytest.raises(ValueError, match="fingerprint mismatch"):
        ingest_full_pipeline_results(manifest_path, result_path)


def test_real_result_ingestion_stays_blocked_without_trusted_provenance_verifier(tmp_path):
    manifest_path, result_path, data = _fixture(tmp_path)
    data["execution_mode"] = "REAL"
    data["runtime_environment"] = "STAGING_ISOLATED"
    result_path.write_text(json.dumps(data), encoding="utf-8")

    with pytest.raises(ValueError, match="trusted approval/provenance verifier"):
        ingest_full_pipeline_results(manifest_path, result_path)


def test_success_outcome_cannot_hide_unknown_pipeline_stage(tmp_path):
    manifest_path, result_path, data = _fixture(tmp_path)
    data["results"][0]["stages"][0]["outcome"] = "UNKNOWN"
    data["results"][0]["stages"][0]["failure_code"] = "STAGE_EVIDENCE_MISSING"
    result_path.write_text(json.dumps(data), encoding="utf-8")

    with pytest.raises(ValueError, match="successful samples require successful outcomes"):
        ingest_full_pipeline_results(manifest_path, result_path)
