from benchmarks.evaluation_metrics import (
    MetricResult,
    aggregate_metric_results,
    calculate_action_item_prf,
    calculate_cer,
    calculate_der,
    calculate_evidence_reference_validity,
    calculate_ocr_exact_match,
    calculate_summary_rubric,
    calculate_wer,
)


def test_wer_cer_and_ocr_normalization_and_empty_reference_contract():
    assert calculate_wer("Hello, world!", "hello world").value == 0
    assert calculate_wer("one two", "one three").value == 0.5
    assert calculate_wer("   ", "text").status == "UNAVAILABLE"
    assert calculate_cer("café", "cafe").value == 0.25
    assert calculate_cer("", "text").reason == "EMPTY_REFERENCE"
    assert calculate_ocr_exact_match(" FLOWER ", "flower").value == 1.0


def test_action_item_matching_is_exact_and_one_to_one_with_explicit_zero_denominator():
    reference = [{"title": "Prepare report", "assignee": "Minh", "deadline": "2026-12-15"}]
    duplicate_predictions = [
        {"title": "Prepare report", "assignee": "Minh", "deadline": "2026-12-15"},
        {"title": "Prepare report", "assignee": "Minh", "deadline": "2026-12-15"},
    ]
    metric = calculate_action_item_prf(reference, duplicate_predictions)
    assert metric.details["true_positive"] == 1
    assert metric.details["false_positive"] == 1
    assert metric.details["false_negative"] == 0
    assert metric.details["precision"] == 0.5
    assert metric.details["recall"] == 1.0
    assert metric.value == 2 / 3
    assert metric.details["assignee_accuracy"] == 1.0

    missing = calculate_action_item_prf(reference, [])
    assert missing.value == 0
    assert missing.details["precision"] == 0
    assert missing.details["recall"] == 0

    no_reference = calculate_action_item_prf([], duplicate_predictions)
    assert no_reference.details["precision"] == 0
    assert no_reference.details["recall"] is None
    assert no_reference.value is None
    both_empty = calculate_action_item_prf([], [])
    assert both_empty.value is None
    assert both_empty.reason == "ZERO_DENOMINATOR"


def test_metric_aggregates_use_counts_and_preserve_unavailable_samples():
    aggregate = aggregate_metric_results("WER", [
        calculate_wer("a b", "a b"),
        calculate_wer("a", "b"),
        calculate_wer("", "not scored"),
    ], total_samples=3)
    assert aggregate["value"] == 1 / 3
    assert aggregate["numerator"] == 1
    assert aggregate["denominator"] == 3
    assert aggregate["metric_sample_count"] == 2
    assert aggregate["unavailable_sample_count"] == 1

    prf = aggregate_metric_results("ACTION_ITEM_PRF", [
        calculate_action_item_prf([{"title": "a"}], [{"title": "a"}]),
        calculate_action_item_prf([{"title": "b"}], []),
    ], total_samples=2)
    assert prf["true_positive"] == 1
    assert prf["false_negative"] == 1
    assert prf["f1"] == 2 / 3


def test_der_uses_zero_collar_reject_overlap_and_optimal_speaker_mapping():
    reference = [
        {"start_ms": 0, "end_ms": 100, "speaker_id": "A"},
        {"start_ms": 100, "end_ms": 200, "speaker_id": "B"},
    ]
    swapped_labels = [
        {"start_ms": 0, "end_ms": 100, "speaker_id": "X"},
        {"start_ms": 100, "end_ms": 200, "speaker_id": "Y"},
    ]
    assert calculate_der(reference, swapped_labels).value == 0
    assert calculate_der(reference, reference[:1]).details["miss_ms"] == 100
    overlap = [reference[0], {"start_ms": 50, "end_ms": 100, "speaker_id": "B"}]
    rejected = calculate_der(overlap, reference)
    assert rejected.status == "INVALID_INPUT"
    assert rejected.details["collar_ms"] == 0
    assert rejected.details["overlap_policy"] == "REJECT"
    assert calculate_der([], reference).reason == "EMPTY_REFERENCE"


def test_evidence_and_rubric_metrics_keep_missing_labels_unavailable():
    refs = calculate_evidence_reference_validity(["S1", "BAD"], ["S1"])
    assert refs.value == 0.5
    assert refs.details["invalid_references"] == ["BAD"]
    assert calculate_summary_rubric(None, label_source=None).status == "UNAVAILABLE"
    assert calculate_summary_rubric({"factuality": 4, "coverage": 3}, label_source="REVIEWER").value == 3.5
    assert calculate_summary_rubric({"factuality": 5}, label_source="HEURISTIC").reason == "LABEL_SOURCE_NOT_APPROVED"


def test_explicit_unavailable_metric_is_not_converted_to_zero():
    result = aggregate_metric_results("LATENCY", [MetricResult("LATENCY", None, "UNAVAILABLE",
                                                                  reason="MOCK_RUN")], total_samples=1)
    assert result["value"] is None
    assert result["metric_sample_count"] == 0
    assert result["unavailable_sample_count"] == 1
