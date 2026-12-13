import json
from pathlib import Path
from dataclasses import replace

import pytest

from app.schemas.meeting_summary import SCHEMA_VERSION
from app.services.meeting_summary_prompt import PROMPT_VERSION
from benchmarks.evaluation_report import build_report, render_markdown, write_report
from benchmarks.evaluation_report import compare_runs
from benchmarks.evaluation_runner import (
    EvaluationArm,
    EvaluationBlocked,
    _calculate_requested_metrics,
    run_ab_evaluation,
)
from benchmarks.evaluation_manifest import load_dataset_manifest
from benchmarks.mock_adapters import FixedOutputMockAdapter
from benchmarks.run_synthetic_evaluation import build_mock_arms


FIXTURE_MANIFEST = Path(__file__).parent / "fixtures" / "evaluation" / "synthetic_dataset_manifest.json"
PROMPT_IDENTIFIER = "meeting-summary"


def _run(arms):
    return run_ab_evaluation(
        FIXTURE_MANIFEST,
        arms,
        prompt_identifier=PROMPT_IDENTIFIER,
        prompt_version=PROMPT_VERSION,
    )


def test_mock_ab_runner_pins_metadata_uses_identical_inputs_and_keeps_failures():
    arms = build_mock_arms()
    run = _run(arms)

    assert run["report_status"] == "MOCK_EVALUATION"
    assert run["external_provider_calls"] == 0
    assert run["production_callbacks"] == 0
    assert run["production_usage_writes"] == 0
    assert run["prompt"]["output_schema_version"] == SCHEMA_VERSION
    assert run["prompt"]["identifier"] == "meeting-summary"
    assert run["source_tree_clean"] is False
    assert arms[0].adapter.calls == ["SYN-LLM-001", "SYN-LLM-002"]
    assert arms[1].adapter.calls == ["SYN-LLM-001", "SYN-LLM-002"]
    assert "Minh sẽ chuẩn bị danh sách kiểm tra triển khai." in arms[0].adapter.requests[0].input_data["prompt"]
    assert arms[0].adapter.requests[0].inference_parameters == {}

    by_key = {(item["sample_id"], item["provider"]): item for item in run["results"]}
    assert by_key[("SYN-LLM-001", "LOCAL")]["input_fingerprint"] == by_key[("SYN-LLM-001", "GEMINI")]["input_fingerprint"]
    assert by_key[("SYN-LLM-001", "LOCAL")]["context_fingerprint"] == by_key[("SYN-LLM-001", "GEMINI")]["context_fingerprint"]
    assert by_key[("SYN-LLM-001", "LOCAL")]["model_config_version"] == "mock-local-config.synthetic-1"
    assert by_key[("SYN-LLM-002", "GEMINI")]["status"] == "FAILED"
    assert by_key[("SYN-LLM-002", "GEMINI")]["failure_classification"] == "PROVIDER_FAILURE"
    assert by_key[("SYN-LLM-002", "GEMINI")]["metrics"]["ACTION_ITEM_PRF"]["status"] == "UNAVAILABLE"
    assert by_key[("SYN-LLM-002", "GEMINI")]["metrics"]["LATENCY"]["value"] is None
    assert by_key[("SYN-LLM-002", "GEMINI")]["inference_latency_ms"] is None
    assert "raw_output" not in by_key[("SYN-LLM-001", "LOCAL")]
    missing_task = by_key[("SYN-LLM-002", "LOCAL")]["error_observations"][0]
    assert missing_task["category"] == "MISSING_ACTION_ITEMS"
    assert missing_task["cause_status"] == "OBSERVED"
    assert missing_task["verified_cause"] is None


def test_report_keeps_mock_label_failures_and_metric_denominators(tmp_path):
    run = _run(build_mock_arms())
    report = build_report(run)
    markdown = render_markdown(report)
    assert "MOCK_EVALUATION" in markdown
    assert "not model quality or inference measurements" in markdown
    assert "SYN-LLM-002" in markdown and "FAILED" in markdown
    assert report["aggregate"]["GEMINI"]["metrics"]["ACTION_ITEM_PRF"]["sample_count"] == 2
    assert report["aggregate"]["GEMINI"]["metrics"]["ACTION_ITEM_PRF"]["unavailable_sample_count"] == 1
    json_path, markdown_path = write_report(report, tmp_path)
    assert json.loads(json_path.read_text())["report_status"] == "MOCK_EVALUATION"
    assert markdown_path.read_text() == markdown


def test_json_schema_and_evidence_failures_are_distinguished_and_retained():
    arms = build_mock_arms()
    local = arms[0].adapter
    gemini = arms[1].adapter
    local.outputs["SYN-LLM-001"] = "{not-json"
    local.outputs["SYN-LLM-002"] = local.outputs["SYN-LLM-001"]
    gemini.outputs["SYN-LLM-001"] = "{}"
    gemini.failures.pop("SYN-LLM-002")
    # A valid DTO with a citation outside the per-sample allowlist.
    invalid_refs = json.loads(build_mock_arms()[0].adapter.outputs["SYN-LLM-001"])
    invalid_refs["executive_summary_refs"] = ["S99"]
    invalid_refs["action_items"][0]["source_refs"] = ["S99"]
    gemini.outputs["SYN-LLM-002"] = json.dumps(invalid_refs)
    run = _run(arms)
    result = {(item["sample_id"], item["provider"]): item for item in run["results"]}

    assert result[("SYN-LLM-001", "LOCAL")]["failure_classification"] == "JSON_INVALID"
    assert result[("SYN-LLM-001", "LOCAL")]["metrics"]["JSON_VALIDITY"]["value"] == 0
    assert result[("SYN-LLM-001", "LOCAL")]["metrics"]["SCHEMA_VALIDITY"]["status"] == "UNAVAILABLE"
    assert result[("SYN-LLM-001", "GEMINI")]["failure_classification"] == "SCHEMA_INVALID"
    assert result[("SYN-LLM-001", "GEMINI")]["metrics"]["SCHEMA_VALIDITY"]["value"] == 0
    assert result[("SYN-LLM-002", "GEMINI")]["failure_classification"] == "EVIDENCE_REFERENCE_INVALID"
    assert result[("SYN-LLM-002", "GEMINI")]["metrics"]["EVIDENCE_REF_VALIDITY"]["value"] == 0


def test_real_adapter_and_real_execution_are_blocked_before_invocation():
    class RealAdapter:
        provider = "LOCAL"
        is_mock = False
        called = False

        def generate(self, request):
            self.called = True
            raise AssertionError("must never invoke a real adapter")

    real = RealAdapter()
    mock = FixedOutputMockAdapter("GEMINI", "mock", "mock-config", {})
    arms = [
        EvaluationArm("LOCAL", "qwen2.5:7b-instruct-q4_K_M", None, "local-config", real),
        EvaluationArm("GEMINI", "gemini-model", None, "gemini-config", mock),
    ]
    run = _run(arms)
    assert real.called is False
    assert all(item["status"] == "BLOCKED" for item in run["results"] if item["provider"] == "LOCAL")
    with pytest.raises(EvaluationBlocked):
        run_ab_evaluation(FIXTURE_MANIFEST, build_mock_arms(),
                          prompt_identifier=PROMPT_IDENTIFIER, prompt_version=PROMPT_VERSION,
                          execution_mode="REAL")


def test_unapproved_dataset_is_blocked_without_calling_any_adapter(tmp_path):
    manifest_data = json.loads(FIXTURE_MANIFEST.read_text())
    manifest_data["samples"][0]["data_usage_permission"] = "UNKNOWN"
    manifest_data["samples"][0]["annotation_status"] = "NONE"
    manifest_data["samples"][0]["ground_truth_kinds"] = []
    manifest_data["samples"][0]["ground_truth_artifact"] = None
    manifest_data["samples"][0]["metrics"] = [
        "JSON_VALIDITY", "SCHEMA_VALIDITY", "EVIDENCE_REF_VALIDITY", "LATENCY", "TOKENS"
    ]
    manifest_data["samples"][0]["source_provenance"] = "UNVERIFIED_SOURCE_POLICY_TEST"
    # Use a temporary manifest next to copied local inputs/labels.
    for filename in ("synthetic_inputs.json", "synthetic_ground_truth.json"):
        (tmp_path / filename).write_text((FIXTURE_MANIFEST.parent / filename).read_text())
    for item in manifest_data["samples"]:
        item["input_artifact"] = "synthetic_inputs.json#" + item["sample_id"]
        if item["ground_truth_artifact"]:
            item["ground_truth_artifact"] = "synthetic_ground_truth.json#" + item["sample_id"]
    manifest_path = tmp_path / "manifest.json"
    manifest_path.write_text(json.dumps(manifest_data))
    arms = build_mock_arms()
    run = run_ab_evaluation(manifest_path, arms,
                            prompt_identifier=PROMPT_IDENTIFIER, prompt_version=PROMPT_VERSION)
    blocked = [item for item in run["results"] if item["sample_id"] == "SYN-LLM-001"]
    assert all(item["status"] == "BLOCKED" for item in blocked)
    assert "SYN-LLM-001" not in arms[0].adapter.calls


def test_registry_renders_pinned_prompt_and_compare_runs_pairs_same_context():
    first_arms = build_mock_arms()
    first = _run(first_arms)
    second_arms = build_mock_arms()
    second_arms[0] = replace(second_arms[0], inference_parameters={"temperature": 0.1, "max_tokens": 2048})
    second = run_ab_evaluation(
        FIXTURE_MANIFEST,
        second_arms,
        prompt_identifier=PROMPT_IDENTIFIER,
        prompt_version="meeting-summary.synthetic-release-2",
        prompt_template="Alternate pinned instruction: {{evidence_blocks}}",
        prompt_variables={"evidence_blocks": "array"},
    )
    assert second_arms[0].adapter.requests[0].inference_parameters == {"temperature": 0.1, "max_tokens": 2048}
    assert first["results"][0]["input_fingerprint"] != second["results"][0]["input_fingerprint"]
    assert first["results"][0]["context_fingerprint"] == second["results"][0]["context_fingerprint"]
    comparison = compare_runs(first, second)
    assert comparison["status"] == "MOCK_COMPARISON"
    assert comparison["paired_sample_provider_count"] == 4
    assert comparison["unpaired_sample_provider_count"] == 0


def test_per_call_telemetry_requires_real_measurements_and_keeps_partial_tokens_unavailable():
    manifest, loaded = load_dataset_manifest(FIXTURE_MANIFEST)
    sample = manifest.samples[0]
    real_metrics = _calculate_requested_metrics(
        sample, loaded[sample.sample_id], None, None, None, None, ["S1"],
        output_available=False,
        adapter_is_mock=False,
        inference_latency_ms=42,
        input_tokens=17,
        output_tokens=None,
    )
    assert real_metrics["LATENCY"]["value"] == 42
    assert real_metrics["LATENCY"]["details"]["measurement_scope"] == "PER_CALL_LOCAL_CLIENT"
    assert real_metrics["TOKENS"]["status"] == "UNAVAILABLE"
    assert real_metrics["TOKENS"]["value"] is None

    mock_metrics = _calculate_requested_metrics(
        sample, loaded[sample.sample_id], None, None, None, None, ["S1"],
        output_available=False,
        adapter_is_mock=True,
        inference_latency_ms=42,
        input_tokens=17,
        output_tokens=9,
    )
    assert mock_metrics["LATENCY"]["status"] == "UNAVAILABLE"
    assert mock_metrics["TOKENS"]["status"] == "UNAVAILABLE"
