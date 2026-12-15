"""Mock-only executable for bounded storage workload and failure-control paths.

DRY_RUN is the default. STAGING stays blocked because a plan assertion is not a
trusted target approval and the repository has no staging authority verifier.
MOCK operates only on local scripted responses and never opens a network client.
"""

from __future__ import annotations

import argparse
import json
import threading
import time
from concurrent.futures import FIRST_COMPLETED, Future, ThreadPoolExecutor, wait
from dataclasses import dataclass, field
from pathlib import Path
from typing import Mapping
from uuid import uuid4

from storage_lifecycle_plan import MAX_REQUESTS, validate_plan


MAX_MOCK_RETRIES = 2
MAX_MOCK_DELAY_SECONDS = 0.25
IDEMPOTENT_SCENARIOS = {"duplicate_upload", "storage_metadata_only"}


@dataclass(frozen=True)
class MockResponse:
    status_code: int = 200
    headers: Mapping[str, str] = field(default_factory=dict)
    integrity_mismatch: bool = False
    target_scope_mismatch: bool = False
    timeout: bool = False
    delay_seconds: float = 0.0


class MockStorageAdapter:
    """Local response script. This class has no socket, filesystem, or storage I/O."""

    is_mock = True

    def __init__(self, scripted_responses: Mapping[str, list[MockResponse]] | None = None):
        self._script = {name: list(values) for name, values in (scripted_responses or {}).items()}
        for responses in self._script.values():
            if any(type(response) is not MockResponse
                   or not 0 <= response.delay_seconds <= MAX_MOCK_DELAY_SECONDS
                   for response in responses):
                raise ValueError("mock response delay or type is invalid")
        self._calls: list[tuple[str, int]] = []
        self._lock = threading.Lock()

    @property
    def calls(self) -> tuple[tuple[str, int], ...]:
        with self._lock:
            return tuple(self._calls)

    def execute(self, scenario: str, operation_index: int) -> MockResponse:
        with self._lock:
            self._calls.append((scenario, operation_index))
            responses = self._script.get(scenario, [])
            response = responses.pop(0) if responses else self._default_response(scenario)
        if response.delay_seconds > 0:
            time.sleep(response.delay_seconds)
        return response

    @staticmethod
    def _default_response(scenario: str) -> MockResponse:
        if scenario == "storage_metadata_only":
            return MockResponse(status_code=403)
        if scenario == "storage_unavailable_mock":
            return MockResponse(status_code=503)
        if scenario == "worker_interruption_mock":
            return MockResponse(status_code=503, timeout=True)
        return MockResponse()


class _RequestBudget:
    def __init__(self, maximum: int):
        self.maximum = maximum
        self.count = 0
        self.lock = threading.Lock()

    def consume(self) -> bool:
        with self.lock:
            if self.count >= self.maximum:
                return False
            self.count += 1
            return True


def _retry_after_seconds(headers: Mapping[str, str], maximum: float) -> float | None:
    raw = next((value for key, value in headers.items() if key.lower() == "retry-after"), None)
    if raw is None:
        return None
    try:
        value = float(raw)
    except (TypeError, ValueError):
        return None
    if value < 0:
        return None
    return min(value, maximum)


class StorageWorkloadExecutor:
    def __init__(self, *, monotonic=time.monotonic, sleep=time.sleep):
        self._monotonic = monotonic
        self._sleep = sleep

    def run(
        self,
        plan: object,
        *,
        mode: str = "DRY_RUN",
        operations: int | None = None,
        adapter: MockStorageAdapter | None = None,
        output_path: Path | None = None,
    ) -> dict[str, Any]:
        run_id = str(uuid4())
        errors = validate_plan(plan)
        if errors:
            return self._finish({
                "status": "BLOCKED",
                "run_id": run_id,
                "execution_mode": mode,
                "blockers": errors,
                "requested_operations": 0,
                "executed_operations": 0,
                "simulated_success_count": 0,
                "simulated_failure_count": 0,
                "skipped_count": 0,
                "operation_results": [],
                "resource_inventory": [],
                "real_network_requests": 0,
                "physical_delete_performed": False,
            }, output_path)
        if mode == "DRY_RUN":
            planned = min(len(plan["scenarios"]), plan["max_requests"]) if operations is None else operations
            if type(planned) is not int or not 1 <= planned <= plan["max_requests"]:
                return self._finish(self._blocked(run_id, mode, "OPERATION_COUNT_OUT_OF_BOUNDS"), output_path)
            return self._finish({
                "status": "DRY_RUN_NO_NETWORK",
                "run_id": run_id,
                "execution_mode": mode,
                "requested_operations": planned,
                "executed_operations": 0,
                "simulated_success_count": 0,
                "simulated_failure_count": 0,
                "skipped_count": planned,
                "operation_results": [],
                "resource_inventory": [],
                "real_network_requests": 0,
                "physical_delete_performed": False,
                "stop_reason": "DRY_RUN_DOES_NOT_CONTACT_SERVICES",
            }, output_path)
        if mode == "STAGING":
            return self._finish(self._blocked(
                run_id,
                mode,
                "TRUSTED_STAGING_TARGET_AUTHORITY_UNAVAILABLE",
                "TARGET_SCOPE_BOOLEAN_IS_NOT_AUTHORIZATION",
            ), output_path)
        if mode != "MOCK":
            return self._finish(self._blocked(run_id, mode, "EXECUTION_MODE_INVALID"), output_path)
        if type(adapter) is not MockStorageAdapter:
            return self._finish(self._blocked(run_id, mode, "BUILTIN_MOCK_ADAPTER_REQUIRED"), output_path)

        requested = min(len(plan["scenarios"]), plan["max_requests"]) if operations is None else operations
        if type(requested) is not int or not 1 <= requested <= plan["max_requests"]:
            return self._finish(self._blocked(run_id, mode, "OPERATION_COUNT_OUT_OF_BOUNDS"), output_path)

        deadline = self._monotonic() + plan["max_duration_seconds"]
        budget = _RequestBudget(plan["max_requests"])
        futures: dict[Future, tuple[int, str]] = {}
        results: list[dict[str, Any]] = []
        next_index = 0
        stop_reason: str | None = None
        max_in_flight = 0
        executor = ThreadPoolExecutor(max_workers=plan["max_concurrency"])
        try:
            while next_index < requested or futures:
                while (stop_reason is None and next_index < requested
                       and len(futures) < plan["max_concurrency"]):
                    if self._monotonic() >= deadline:
                        stop_reason = "MAX_DURATION_REACHED"
                        break
                    scenario = plan["scenarios"][next_index % len(plan["scenarios"])]
                    index = next_index
                    future = executor.submit(
                        self._run_one, adapter, budget, plan, scenario, index, deadline,
                    )
                    futures[future] = (index, scenario)
                    next_index += 1
                    max_in_flight = max(max_in_flight, len(futures))

                if not futures:
                    break
                remaining = deadline - self._monotonic()
                if remaining <= 0:
                    stop_reason = stop_reason or "MAX_DURATION_REACHED"
                    for future in futures:
                        future.cancel()
                    break
                done, _ = wait(futures, timeout=remaining, return_when=FIRST_COMPLETED)
                if not done:
                    stop_reason = "MAX_DURATION_REACHED"
                    for future in futures:
                        future.cancel()
                    break
                for future in done:
                    index, scenario = futures.pop(future)
                    try:
                        result = future.result()
                    except Exception as exc:
                        result = self._operation_record(
                            index, scenario, "MOCK_FAILURE_SIMULATED", None, 0,
                            failure_code=f"MOCK_ADAPTER_{type(exc).__name__.upper()}",
                        )
                    results.append(result)
                    if result.get("integrity_mismatch"):
                        stop_reason = "INTEGRITY_MISMATCH"
                    elif result.get("target_scope_mismatch"):
                        stop_reason = "TARGET_SCOPE_MISMATCH"
                    elif result["outcome"] == "MOCK_FAILURE_SIMULATED":
                        stop_reason = "FIRST_SIMULATED_FAILURE_STOPPED_NO_ERROR_THRESHOLD_DEFINED"
                if stop_reason:
                    for future in futures:
                        future.cancel()
            submitted = next_index
        finally:
            executor.shutdown(wait=True, cancel_futures=True)

        for future, (index, scenario) in list(futures.items()):
            if future.cancelled():
                results.append(self._operation_record(
                    index, scenario, "SKIPPED", None, 0, failure_code="STOP_CONDITION_REACHED",
                ))
                continue
            try:
                results.append(future.result())
            except Exception as exc:
                results.append(self._operation_record(
                    index, scenario, "MOCK_FAILURE_SIMULATED", None, 0,
                    failure_code=f"MOCK_ADAPTER_{type(exc).__name__.upper()}",
                ))

        results.sort(key=lambda item: item["operation_index"])
        simulated_success = sum(item["outcome"] == "MOCK_SIMULATED" for item in results)
        simulated_failure = sum(item["outcome"] == "MOCK_FAILURE_SIMULATED" for item in results)
        skipped = max(0, requested - submitted) + sum(item["outcome"] == "SKIPPED" for item in results)
        executed = sum(item["outcome"] in {"MOCK_SIMULATED", "MOCK_FAILURE_SIMULATED"} for item in results)
        report = {
            "status": "MOCK_SIMULATION",
            "run_id": run_id,
            "execution_mode": "MOCK",
            "requested_operations": requested,
            "executed_operations": executed,
            "simulated_success_count": simulated_success,
            "simulated_failure_count": simulated_failure,
            "skipped_count": skipped,
            "operation_results": results,
            "resource_inventory": [],
            "real_network_requests": 0,
            "physical_delete_performed": False,
            "automatic_cleanup_performed": False,
            "max_concurrency_observed": max_in_flight,
            "configured_max_concurrency": plan["max_concurrency"],
            "request_budget_used": budget.count,
            "request_budget_limit": plan["max_requests"],
            "harness_elapsed_ms": None,
            "stop_reason": stop_reason or "MOCK_OPERATIONS_COMPLETE",
            "acceptance_thresholds": "UNCONFIGURED",
            "performance_measurements": "UNAVAILABLE_MOCK",
        }
        return self._finish(report, output_path)

    def _run_one(self, adapter, budget, plan, scenario, index, deadline):
        retry_count = 0
        timeout_count = 0
        last_response = None
        while True:
            if self._monotonic() >= deadline:
                return self._operation_record(
                    index, scenario, "SKIPPED", None, retry_count,
                    failure_code="MAX_DURATION_REACHED",
                )
            if not budget.consume():
                return self._operation_record(
                    index, scenario, "SKIPPED", None, retry_count,
                    failure_code="REQUEST_BUDGET_EXHAUSTED",
                )
            response = adapter.execute(scenario, index)
            last_response = response
            if response.timeout:
                timeout_count += 1
                return self._operation_record(
                    index, scenario, "MOCK_FAILURE_SIMULATED", response.status_code,
                    retry_count, timeout_count=timeout_count, failure_code="MOCK_TIMEOUT",
                )
            retryable = (scenario in IDEMPOTENT_SCENARIOS
                         and response.status_code == 429
                         and retry_count < MAX_MOCK_RETRIES)
            delay = _retry_after_seconds(response.headers, min(5.0, float(plan["request_timeout_seconds"])))
            if retryable and delay is not None:
                if delay > deadline - self._monotonic():
                    return self._operation_record(
                        index, scenario, "MOCK_FAILURE_SIMULATED", response.status_code,
                        retry_count, failure_code="RETRY_AFTER_EXCEEDS_RUN_DEADLINE",
                    )
                retry_count += 1
                if delay:
                    self._sleep(delay)
                continue
            break
        if last_response.status_code < 200 or last_response.status_code >= 300:
            return self._operation_record(
                index, scenario, "MOCK_FAILURE_SIMULATED", last_response.status_code,
                retry_count, timeout_count=timeout_count,
                failure_code=f"MOCK_HTTP_{last_response.status_code}",
                integrity_mismatch=last_response.integrity_mismatch,
                target_scope_mismatch=last_response.target_scope_mismatch,
            )
        return self._operation_record(
            index, scenario, "MOCK_SIMULATED", last_response.status_code,
            retry_count, timeout_count=timeout_count,
            integrity_mismatch=last_response.integrity_mismatch,
            target_scope_mismatch=last_response.target_scope_mismatch,
        )

    @staticmethod
    def _operation_record(
        index, scenario, outcome, status_code, retry_count, *, timeout_count=0,
        failure_code=None, integrity_mismatch=False, target_scope_mismatch=False,
    ):
        return {
            "operation_index": index,
            "scenario": scenario,
            "outcome": outcome,
            "simulated_http_status": status_code,
            "retry_count": retry_count,
            "timeout_count": timeout_count,
            "operation_latency_ms": None,
            "failure_code": failure_code,
            "integrity_mismatch": integrity_mismatch,
            "target_scope_mismatch": target_scope_mismatch,
        }

    @staticmethod
    def _blocked(run_id, mode, *blockers):
        return {
            "status": "BLOCKED",
            "run_id": run_id,
            "execution_mode": mode,
            "blockers": list(blockers),
            "requested_operations": 0,
            "executed_operations": 0,
            "simulated_success_count": 0,
            "simulated_failure_count": 0,
            "skipped_count": 0,
            "operation_results": [],
            "resource_inventory": [],
            "real_network_requests": 0,
            "physical_delete_performed": False,
            "automatic_cleanup_performed": False,
        }

    @staticmethod
    def _finish(report: dict[str, Any], output_path: Path | None) -> dict[str, Any]:
        if output_path is None:
            return report
        if not output_path.is_absolute():
            report["status"] = "REPORT_BLOCKED"
            report.setdefault("blockers", []).append("OUTPUT_PATH_MUST_BE_ABSOLUTE")
            return report
        output_path.parent.mkdir(parents=True, exist_ok=True)
        markdown_path = output_path.with_suffix(".md")
        if output_path.exists() or markdown_path.exists():
            report["status"] = "REPORT_BLOCKED"
            report.setdefault("blockers", []).append("REPORT_ALREADY_EXISTS")
            return report
        with output_path.open("x", encoding="utf-8", newline="") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=2, allow_nan=False)
            handle.write("\n")
        with markdown_path.open("x", encoding="utf-8", newline="") as handle:
            handle.write(render_markdown(report))
        report["output_paths"] = [str(output_path), str(markdown_path)]
        return report


def render_markdown(report: Mapping[str, Any]) -> str:
    lines = [
        "# SmartRec Storage Workload Execution Report",
        "",
        f"**Status:** `{report.get('status', 'UNKNOWN')}`",
        "",
        "MOCK_SIMULATION results are scripted control-flow evidence. They are not storage service measurements or empirical load results.",
        "",
        "## Run summary",
        "",
        f"- Run ID: `{report.get('run_id')}`",
        f"- Mode: `{report.get('execution_mode')}`",
        f"- Requested operations: {report.get('requested_operations', 0)}",
        f"- Executed/simulated operations: {report.get('executed_operations', 0)}",
        f"- Simulated responses: {report.get('simulated_success_count', 0)} success-like, {report.get('simulated_failure_count', 0)} failure-like",
        f"- Real network requests: {report.get('real_network_requests', 0)}",
        f"- Stop reason: `{report.get('stop_reason', 'NOT_RUN')}`",
        f"- Performance measurements: `{report.get('performance_measurements', 'UNAVAILABLE')}`",
        "",
        "## Per-operation outcomes",
        "",
        "| Index | Scenario | Outcome | Simulated HTTP status | Retries | Timeout |",
        "|---:|---|---|---:|---:|---:|",
    ]
    for item in report.get("operation_results", []):
        lines.append(
            f"| {item.get('operation_index')} | {item.get('scenario')} | {item.get('outcome')} | "
            f"{item.get('simulated_http_status') or '—'} | {item.get('retry_count', 0)} | "
            f"{item.get('timeout_count', 0)} |"
        )
    blockers = report.get("blockers", [])
    if blockers:
        lines.extend(["", "## Blockers", "", *[f"- `{blocker}`" for blocker in blockers]])
    lines.extend([
        "",
        "Physical deletion: disabled. Automatic cleanup: disabled. Test-created resource inventory: empty for mock execution.",
        "",
    ])
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", required=True, type=Path)
    parser.add_argument("--mode", choices=("DRY_RUN", "MOCK", "STAGING"), default="DRY_RUN")
    parser.add_argument("--operations", type=int)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args(argv)
    try:
        plan = json.loads(args.plan.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        print(json.dumps({"status": "BLOCKED", "blocker": f"PLAN_{type(exc).__name__.upper()}"}))
        return 2
    adapter = MockStorageAdapter() if args.mode == "MOCK" else None
    report = StorageWorkloadExecutor().run(
        plan,
        mode=args.mode,
        operations=args.operations,
        adapter=adapter,
        output_path=args.output,
    )
    print(json.dumps({key: report[key] for key in (
        "status", "run_id", "execution_mode", "requested_operations", "executed_operations",
        "real_network_requests", "stop_reason",
    ) if key in report}, indent=2))
    return 0 if report.get("status") in {"DRY_RUN_NO_NETWORK", "MOCK_SIMULATION"} else 2


if __name__ == "__main__":
    raise SystemExit(main())
