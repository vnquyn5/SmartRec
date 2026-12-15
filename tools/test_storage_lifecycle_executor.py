import copy
import json
from pathlib import Path

from storage_lifecycle_executor import MockResponse, MockStorageAdapter, StorageWorkloadExecutor


EXAMPLE_PATH = Path(__file__).with_name("storage_lifecycle_plan.example.json")


def _plan():
    return json.loads(EXAMPLE_PATH.read_text(encoding="utf-8"))


def test_dry_run_is_default_and_records_zero_network_or_resource_operations():
    report = StorageWorkloadExecutor().run(_plan(), operations=3)

    assert report["status"] == "DRY_RUN_NO_NETWORK"
    assert report["execution_mode"] == "DRY_RUN"
    assert report["requested_operations"] == 3
    assert report["executed_operations"] == 0
    assert report["real_network_requests"] == 0
    assert report["resource_inventory"] == []
    assert report["physical_delete_performed"] is False


def test_staging_remains_blocked_even_when_plan_has_scope_boolean():
    plan = _plan()
    adapter = MockStorageAdapter()

    report = StorageWorkloadExecutor().run(plan, mode="STAGING", adapter=adapter)

    assert report["status"] == "BLOCKED"
    assert "TRUSTED_STAGING_TARGET_AUTHORITY_UNAVAILABLE" in report["blockers"]
    assert "TARGET_SCOPE_BOOLEAN_IS_NOT_AUTHORIZATION" in report["blockers"]
    assert adapter.calls == ()
    assert report["real_network_requests"] == 0


def test_mock_scheduler_respects_request_and_concurrency_bounds():
    plan = _plan()
    plan["max_requests"] = 8
    plan["max_concurrency"] = 2
    plan["scenarios"] = ["concurrent_upload_download"]
    adapter = MockStorageAdapter({
        "concurrent_upload_download": [MockResponse(delay_seconds=0.02) for _ in range(6)],
    })

    report = StorageWorkloadExecutor(sleep=lambda _: None).run(
        plan, mode="MOCK", operations=6, adapter=adapter,
    )

    assert report["status"] == "MOCK_SIMULATION"
    assert report["executed_operations"] == 6
    assert report["simulated_success_count"] == 6
    assert report["simulated_failure_count"] == 0
    assert report["max_concurrency_observed"] <= 2
    assert report["request_budget_used"] == 6
    assert report["real_network_requests"] == 0
    assert report["performance_measurements"] == "UNAVAILABLE_MOCK"
    assert all(item["operation_latency_ms"] is None for item in report["operation_results"])


def test_invalid_plan_fails_before_mock_scenario_execution():
    plan = _plan()
    plan["max_requests"] = 10_000
    adapter = MockStorageAdapter()

    report = StorageWorkloadExecutor().run(plan, mode="MOCK", adapter=adapter)

    assert report["status"] == "BLOCKED"
    assert any("max_requests" in error for error in report["blockers"])
    assert adapter.calls == ()


def test_requested_operation_count_cannot_exceed_plan_request_limit():
    plan = _plan()
    plan["max_requests"] = 2
    plan["scenarios"] = ["duplicate_upload"]
    adapter = MockStorageAdapter()

    report = StorageWorkloadExecutor().run(plan, mode="MOCK", operations=3, adapter=adapter)

    assert report["status"] == "BLOCKED"
    assert report["blockers"] == ["OPERATION_COUNT_OUT_OF_BOUNDS"]
    assert adapter.calls == ()


def test_retry_after_is_bounded_and_only_retried_for_read_only_scenario():
    plan = _plan()
    plan["scenarios"] = ["duplicate_upload"]
    adapter = MockStorageAdapter({
        "duplicate_upload": [
            MockResponse(status_code=429, headers={"Retry-After": "0"}),
            MockResponse(status_code=200),
        ],
    })

    report = StorageWorkloadExecutor(sleep=lambda _: None).run(
        plan, mode="MOCK", operations=1, adapter=adapter,
    )

    assert report["operation_results"][0]["outcome"] == "MOCK_SIMULATED"
    assert report["operation_results"][0]["retry_count"] == 1
    assert adapter.calls == (("duplicate_upload", 0), ("duplicate_upload", 0))

    mutating_plan = copy.deepcopy(plan)
    mutating_plan["scenarios"] = ["concurrent_upload_download"]
    mutating = MockStorageAdapter({
        "concurrent_upload_download": [
            MockResponse(status_code=429, headers={"Retry-After": "0"}),
            MockResponse(status_code=200),
        ],
    })
    failed = StorageWorkloadExecutor(sleep=lambda _: None).run(
        mutating_plan, mode="MOCK", operations=1, adapter=mutating,
    )
    assert failed["operation_results"][0]["outcome"] == "MOCK_FAILURE_SIMULATED"
    assert failed["operation_results"][0]["retry_count"] == 0
    assert mutating.calls == (("concurrent_upload_download", 0),)


def test_integrity_mismatch_stops_scheduling_and_preserves_skipped_count():
    plan = _plan()
    plan["max_concurrency"] = 1
    plan["scenarios"] = ["storage_unavailable_mock"]
    adapter = MockStorageAdapter({
        "storage_unavailable_mock": [MockResponse(integrity_mismatch=True)],
    })

    report = StorageWorkloadExecutor().run(plan, mode="MOCK", operations=5, adapter=adapter)

    assert report["stop_reason"] == "INTEGRITY_MISMATCH"
    assert report["executed_operations"] == 1
    assert report["skipped_count"] == 4
    assert len(adapter.calls) == 1
    assert report["physical_delete_performed"] is False
    assert report["automatic_cleanup_performed"] is False


def test_mock_timeout_is_recorded_and_no_cleanup_is_attempted():
    plan = _plan()
    plan["scenarios"] = ["worker_interruption_mock"]
    adapter = MockStorageAdapter({
        "worker_interruption_mock": [MockResponse(timeout=True)],
    })

    report = StorageWorkloadExecutor().run(plan, mode="MOCK", operations=1, adapter=adapter)

    operation = report["operation_results"][0]
    assert operation["outcome"] == "MOCK_FAILURE_SIMULATED"
    assert operation["timeout_count"] == 1
    assert report["resource_inventory"] == []
    assert report["physical_delete_performed"] is False
    assert report["automatic_cleanup_performed"] is False


def test_default_mock_reflects_denied_storage_admin_and_unavailable_storage():
    plan = _plan()
    plan["scenarios"] = ["storage_metadata_only"]
    adapter = MockStorageAdapter()

    report = StorageWorkloadExecutor().run(plan, mode="MOCK", operations=1, adapter=adapter)

    assert report["operation_results"][0]["outcome"] == "MOCK_FAILURE_SIMULATED"
    assert report["operation_results"][0]["simulated_http_status"] == 403
    assert report["real_network_requests"] == 0
    assert adapter.calls == (("storage_metadata_only", 0),)


def test_report_is_mock_labeled_and_never_overwrites(tmp_path):
    plan = _plan()
    plan["scenarios"] = ["dry_run_cleanup_mock"]
    output = tmp_path / "storage-run.json"
    adapter = MockStorageAdapter()

    first = StorageWorkloadExecutor().run(
        plan, mode="MOCK", operations=1, adapter=adapter, output_path=output,
    )
    stored = json.loads(output.read_text(encoding="utf-8"))
    markdown = output.with_suffix(".md").read_text(encoding="utf-8")
    assert stored["status"] == "MOCK_SIMULATION"
    assert stored["performance_measurements"] == "UNAVAILABLE_MOCK"
    assert "not storage service measurements" in markdown
    assert "Physical deletion: disabled" in markdown

    second = StorageWorkloadExecutor().run(
        plan, mode="MOCK", operations=1, adapter=MockStorageAdapter(), output_path=output,
    )
    assert second["status"] == "REPORT_BLOCKED"
    assert "REPORT_ALREADY_EXISTS" in second["blockers"]
    assert first["status"] == "MOCK_SIMULATION"
