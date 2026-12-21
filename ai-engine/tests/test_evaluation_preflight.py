from pathlib import Path

from app.services.llm_runtime_config import configuration_version_for
from benchmarks.evaluation_preflight import check_real_execution_preflight


MANIFEST = Path(__file__).parent / "fixtures" / "evaluation" / "synthetic_dataset_manifest.json"


def test_real_execution_preflight_reports_all_approval_and_dataset_blockers(tmp_path):
    result = check_real_execution_preflight(
        MANIFEST,
        execution_mode="REAL",
        provider="LOCAL",
        model_identifier="qwen2.5:7b-instruct-q4_K_M",
        model_config_version=configuration_version_for("qwen2.5:7b-instruct-q4_K_M"),
        prompt_identifier="meeting-summary",
        prompt_version="pinned-release-1",
        prompt_release_fingerprint="sha256:pinned",
        endpoint="http://127.0.0.1:11434/api/generate",
        max_requests=2,
        timeout_seconds=60,
        output_dir=tmp_path,
    )

    assert result.status == "BLOCKED"
    assert result.checked_sample_count == 2
    assert "TRUSTED_APPROVAL_VERIFIER_UNAVAILABLE" in result.blockers
    assert "TARGET_ENDPOINT_APPROVAL_UNVERIFIED" in result.blockers
    assert "APPROVED_INTERNAL_DATA_REQUIRED" in result.blockers
    assert "DATASET_ARTIFACT_VALIDATION_REQUIRES_APPROVAL" in result.blockers
    assert result.checks["dataset_artifacts"] == "BLOCKED"
    assert result.checks["explicit_execution_mode"] == "PASS"
    assert result.checks["request_bound"] == "PASS"
    assert result.checks["timeout_bound"] == "PASS"
    assert not Path(tmp_path, "ab_evaluation.json").exists()


def test_invalid_execution_bounds_are_blocked():
    result = check_real_execution_preflight(
        MANIFEST,
        execution_mode="MOCK",
        provider="LOCAL",
        model_identifier="qwen2.5:7b-instruct-q4_K_M",
        model_config_version="mismatch",
        prompt_identifier="meeting-summary",
        prompt_version="pinned-release-1",
        prompt_release_fingerprint="sha256:pinned",
        endpoint="file:///tmp/model",
        max_requests=51,
        timeout_seconds=181,
        output_dir="relative/output",
    )

    assert result.status == "BLOCKED"
    assert "EXPLICIT_REAL_MODE_REQUIRED" in result.blockers
    assert "PINNED_MODEL_AND_PROMPT_REQUIRED" in result.blockers
    assert "TARGET_ENDPOINT_INVALID" in result.blockers
    assert "REQUEST_COUNT_OUT_OF_BOUNDS" in result.blockers
    assert "TIMEOUT_OUT_OF_BOUNDS" in result.blockers
    assert "ABSOLUTE_OUTPUT_DIRECTORY_REQUIRED" in result.blockers


def test_gemini_preflight_requires_isolated_contract_and_external_approval(tmp_path):
    result = check_real_execution_preflight(
        MANIFEST,
        execution_mode="REAL",
        provider="GEMINI",
        model_identifier="gemini-explicit-test",
        model_config_version="pinned-config",
        prompt_identifier="meeting-summary",
        prompt_version="pinned-release-1",
        prompt_release_fingerprint="sha256:pinned",
        endpoint="https://provider-test.invalid/v1",
        max_requests=2,
        timeout_seconds=60,
        output_dir=tmp_path,
    )

    assert result.status == "BLOCKED"
    assert "TRUSTED_APPROVAL_VERIFIER_UNAVAILABLE" in result.blockers
    assert "EXTERNAL_PROVIDER_APPROVAL_REQUIRED" in result.blockers
    assert "JAVA_EXPLICIT_PROVIDER_EVALUATION_CONTRACT_UNAVAILABLE" in result.blockers
    assert result.checks["gemini_isolated_contract"] == "BLOCKED"
