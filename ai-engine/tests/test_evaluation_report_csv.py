import csv

import pytest

from benchmarks.evaluation_report import write_csv_report


def test_csv_export_preserves_missing_values_without_raw_output_and_escapes_formulas(tmp_path):
    report = {
        "report_status": "MOCK_EVALUATION",
        "aggregate": {},
        "run": {
            "run_id": "csv-test-1",
            "dataset": {"dataset_id": "synthetic", "dataset_version": "1", "sample_count": 1},
            "source_revision": "a" * 40,
            "results": [{
                "sample_id": "=HYPERLINK(\"https://example.invalid\")",
                "provider": "LOCAL",
                "status": "BLOCKED",
                "failure_classification": "EXECUTION_BLOCKED",
                "failure_code": "REAL_ADAPTERS_DISABLED",
                "input_fingerprint": "sha256:fixture",
                "context_fingerprint": None,
                "model_identifier": "qwen2.5:7b-instruct-q4_K_M",
                "model_version": None,
                "model_config_version": "fixture-config",
                "inference_latency_ms": None,
                "usage": None,
                "raw_output": "must not be exported",
                "metrics": {
                    "LATENCY": {
                        "value": None,
                        "status": "UNAVAILABLE",
                        "numerator": None,
                        "denominator": None,
                        "reason": "REAL_ADAPTERS_DISABLED",
                    }
                },
            }],
        },
    }

    path = write_csv_report(report, tmp_path)
    with path.open(encoding="utf-8", newline="") as handle:
        row = next(csv.DictReader(handle))

    assert row["sample_id"].startswith("'=HYPERLINK")
    assert row["metric_status"] == "UNAVAILABLE"
    assert row["metric_value"] == ""
    assert row["denominator"] == ""
    assert "must not be exported" not in path.read_text(encoding="utf-8")
    with pytest.raises(FileExistsError):
        write_csv_report(report, tmp_path)
