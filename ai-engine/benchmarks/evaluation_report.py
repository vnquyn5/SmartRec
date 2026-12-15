"""Machine-readable JSON and Markdown reports; no PDF dependency is added."""

from __future__ import annotations

import json
import csv
import re
from pathlib import Path
from typing import Any

from benchmarks.evaluation_metrics import MetricResult, aggregate_metric_results


def build_report(run: dict[str, Any]) -> dict[str, Any]:
    results = run.get("results", [])
    providers = [arm["provider"] for arm in run.get("arms", [])]
    aggregate: dict[str, Any] = {}
    for provider in providers:
        provider_results = [item for item in results if item.get("provider") == provider]
        metric_names = sorted({name for item in provider_results for name in item.get("metrics", {})})
        metric_summary = {}
        for name in metric_names:
            values = [MetricResult(**item["metrics"][name]) for item in provider_results
                      if name in item.get("metrics", {})]
            metric_summary[name] = aggregate_metric_results(name, values, len(provider_results))
        statuses: dict[str, int] = {}
        for item in provider_results:
            statuses[item.get("status", "UNKNOWN")] = statuses.get(item.get("status", "UNKNOWN"), 0) + 1
        aggregate[provider] = {
            "sample_count": len(provider_results),
            "status_counts": statuses,
            "metrics": metric_summary,
        }
    return {"run": run, "aggregate": aggregate,
            "report_status": run.get("report_status", "EVIDENCE_REQUIRED")}


def full_pipeline_result_to_run(artifact: dict[str, Any]) -> dict[str, Any]:
    """Adapt the existing full-pipeline result contract to the existing reporter."""
    if artifact.get("result_schema") != "smartrec.evaluation.full-pipeline-result.v1":
        raise ValueError("unsupported full-pipeline result schema")
    provider = artifact.get("provider") or "UNKNOWN"
    mode = artifact.get("execution_mode")
    results = []
    for item in artifact.get("results", []):
        results.append({
            "sample_id": item.get("sample_id"),
            "provider": provider,
            "status": item.get("outcome", "UNKNOWN"),
            "failure_classification": None,
            "failure_code": item.get("failure_code"),
            "input_fingerprint": item.get("input_fingerprint"),
            "metrics": {},
        })
    return {
        "report_kind": "FULL_PIPELINE",
        "report_status": "MOCK_EXECUTION" if mode == "MOCK_FIXTURE" else "EVIDENCE_REQUIRED",
        # The existing report builder needs an arm list. A single UNKNOWN/mock
        # arm is descriptive only and is never a Local-vs-Gemini comparison.
        "execution_mode": "MOCK",
        "source_execution_mode": mode,
        "run_id": artifact.get("run_id"),
        "started_at": None,
        "completed_at": None,
        "source_revision": artifact.get("source_revision"),
        "source_tree_clean": artifact.get("source_tree_clean"),
        "dataset": {
            "dataset_id": artifact.get("dataset_id"),
            "dataset_version": artifact.get("dataset_version"),
            "sample_count": len(results),
        },
        "prompt": {
            "identifier": artifact.get("prompt_identifier"),
            "version": artifact.get("prompt_version"),
            "output_schema_version": artifact.get("schema_version"),
        },
        "arms": [{"provider": provider}],
        "results": results,
        "full_pipeline": {
            "pipeline_version": artifact.get("pipeline_version"),
            "provenance_status": artifact.get("provenance_status", "UNAVAILABLE"),
            "model_config_version": artifact.get("model_config_version"),
            "prompt_release_fingerprint": artifact.get("prompt_release_fingerprint"),
            "created_resources": artifact.get("created_resources", []),
            "empirical_metrics": "UNAVAILABLE",
        },
        "external_provider_calls": "NOT_RUN",
    }


def compare_runs(left: dict[str, Any], right: dict[str, Any]) -> dict[str, Any]:
    """Compare two recorded runs over the same dataset and matching input contexts."""
    if (left.get("execution_mode") == "LOCAL_SYNTHETIC"
            or right.get("execution_mode") == "LOCAL_SYNTHETIC"):
        raise ValueError("Local-only synthetic runs cannot be represented as an A/B comparison")
    left_dataset = left.get("dataset", {})
    right_dataset = right.get("dataset", {})
    if (left_dataset.get("dataset_id"), left_dataset.get("dataset_version")) != (
        right_dataset.get("dataset_id"), right_dataset.get("dataset_version")
    ):
        raise ValueError("runs must use the same dataset identifier and version")

    def aggregate_by_provider(run: dict[str, Any]) -> dict[str, dict[str, Any]]:
        return build_report(run)["aggregate"]

    left_aggregate = aggregate_by_provider(left)
    right_aggregate = aggregate_by_provider(right)
    metrics: dict[str, Any] = {}
    for provider in sorted(set(left_aggregate) | set(right_aggregate)):
        before = left_aggregate.get(provider, {}).get("metrics", {})
        after = right_aggregate.get(provider, {}).get("metrics", {})
        metrics[provider] = {}
        for name in sorted(set(before) | set(after)):
            old_value = before.get(name, {}).get("value")
            new_value = after.get(name, {}).get("value")
            metrics[provider][name] = {
                "left_value": old_value,
                "right_value": new_value,
                "delta_right_minus_left": new_value - old_value
                if isinstance(old_value, (int, float)) and isinstance(new_value, (int, float))
                else None,
                "left_status": before.get(name, {}).get("status", "MISSING"),
                "right_status": after.get(name, {}).get("status", "MISSING"),
            }

    def index_contexts(run: dict[str, Any]) -> dict[tuple[str, str], str | None]:
        return {
            (item.get("sample_id", ""), item.get("provider", "")): item.get("context_fingerprint")
            for item in run.get("results", [])
        }

    left_contexts, right_contexts = index_contexts(left), index_contexts(right)
    keys = set(left_contexts) | set(right_contexts)
    paired = [key for key in keys if key in left_contexts and key in right_contexts
              and left_contexts[key] is not None and left_contexts[key] == right_contexts[key]]
    return {
        "status": "MOCK_COMPARISON" if left.get("execution_mode") == right.get("execution_mode") == "MOCK"
        else "RECORDED_RUN_COMPARISON",
        "left_run_id": left.get("run_id"),
        "right_run_id": right.get("run_id"),
        "dataset": {"dataset_id": left_dataset.get("dataset_id"),
                    "dataset_version": left_dataset.get("dataset_version")},
        "paired_sample_provider_count": len(paired),
        "unpaired_sample_provider_count": len(keys) - len(paired),
        "metrics": metrics,
        "interpretation": "Numeric deltas are descriptive; they do not imply statistical significance or acceptance.",
    }


def render_markdown(report: dict[str, Any]) -> str:
    run = report["run"]
    if run.get("report_kind") == "FULL_PIPELINE":
        pipeline = run.get("full_pipeline", {})
        lines = [
            "# SmartRec Full-Pipeline Execution Report",
            "",
            f"**Status:** `{report['report_status']}`",
            "",
            "Mock transport evidence validates the API sequence and result contract only. It is not a live SmartRec run, model inference, or empirical benchmark.",
            "",
            "## Run metadata",
            "",
            f"- Run ID: `{run.get('run_id')}`",
            f"- Dataset: `{run.get('dataset', {}).get('dataset_id')}` / `{run.get('dataset', {}).get('dataset_version')}`",
            f"- Samples: {run.get('dataset', {}).get('sample_count', 0)}",
            f"- Source revision: `{run.get('source_revision') or 'UNAVAILABLE'}`",
            f"- Pipeline version: `{pipeline.get('pipeline_version') or 'UNAVAILABLE'}`",
            f"- Provenance: `{pipeline.get('provenance_status', 'UNAVAILABLE')}`",
            f"- Provider: `{run.get('arms', [{}])[0].get('provider', 'UNKNOWN')}`",
            "- External provider calls: `NOT_RUN`",
            "- Empirical metrics: `UNAVAILABLE`",
            "",
            "## Per-sample outcomes",
            "",
            "| Sample | Outcome | Failure code | Input fingerprint |",
            "|---|---|---|---|",
        ]
        for item in run.get("results", []):
            lines.append(
                f"| `{item.get('sample_id')}` | {item.get('status')} | "
                f"{item.get('failure_code') or '—'} | `{item.get('input_fingerprint') or '—'}` |"
            )
        lines.extend(["", "## Aggregate metrics", "", "No empirical quality or performance metrics are calculated from mock API responses.", ""])
        resources = pipeline.get("created_resources", [])
        if resources:
            lines.extend(["## Test resource inventory", "", "| Sample | Type | Resource ID | State | Follow-up |", "|---|---|---|---|---|"])
            for resource in resources:
                lines.append(
                    f"| `{resource.get('sample_id')}` | {resource.get('resource_type')} | "
                    f"`{resource.get('resource_id') or 'UNKNOWN'}` | {resource.get('state')} | "
                    f"{resource.get('cleanup_action')} |"
                )
            lines.append("")
        lines.extend([
            "## Interpretation",
            "",
            "- Job completion does not establish every pipeline stage outcome; stages absent from the API remain UNKNOWN.",
            "- Raw transcript, summary, action-item text, credentials, and signed URLs are not written to this report.",
            "- Real result ingestion remains blocked until trusted data, target, and provenance verification is available.",
            "",
        ])
        return "\n".join(lines)

    local_only = run.get("execution_mode") == "LOCAL_SYNTHETIC"
    title = "SmartRec Local-only Synthetic Evaluation Report" if local_only else "SmartRec A/B Evaluation Report"
    lines = [
        f"# {title}",
        "",
        f"**Status:** `{report['report_status']}`",
        "",
        (
            "This report records one Local arm over a synthetic fixture. It is a diagnostic run, not a comparative quality benchmark."
            if local_only else
            "This report is generated from the recorded run object. Mock output, harness time, and synthetic labels are not model quality or inference measurements."
        ),
        "",
        "## Run metadata",
        "",
        f"- Run ID: `{run.get('run_id')}`",
        f"- Dataset: `{run.get('dataset', {}).get('dataset_id')}` / `{run.get('dataset', {}).get('dataset_version')}`",
        f"- Samples requested: {run.get('dataset', {}).get('sample_count', 0)}",
        f"- Prompt: `{run.get('prompt', {}).get('identifier')}` / `{run.get('prompt', {}).get('version')}`",
        f"- Output schema: `{run.get('prompt', {}).get('output_schema_version')}`",
        f"- Source revision: `{run.get('source_revision') or 'UNAVAILABLE'}`",
        f"- External provider calls: {run.get('external_provider_calls', 'UNAVAILABLE')}",
        "",
    ]
    if local_only:
        lines.extend([
            "- Comparison scope: Local-only synthetic execution; no Gemini arm was run.",
            "- This report is not an A/B comparison or a model-quality benchmark.",
            f"- Provider invocation: `{', '.join(run.get('provider_invocations', [])) or 'UNAVAILABLE'}`.",
            "",
        ])
    lines.extend([
        "## Per-sample outcomes",
        "",
        "| Sample | Provider | Status | Failure class | Input fingerprint |",
        "|---|---|---|---|---|",
    ])
    for item in run.get("results", []):
        lines.append(
            f"| `{item.get('sample_id')}` | {item.get('provider')} | {item.get('status')} | "
            f"{item.get('failure_classification') or '—'} | `{item.get('input_fingerprint')}` |"
        )
    lines.extend(["", "## Aggregate metrics", ""])
    for provider, summary in report.get("aggregate", {}).items():
        lines.extend([f"### {provider}", "", f"Recorded samples: {summary['sample_count']}; status counts: `{summary['status_counts']}`.", ""])
        if not summary["metrics"]:
            lines.extend(["No metrics were requested.", ""])
            continue
        lines.extend(["| Metric | Value | Metric samples / total | Unavailable | Aggregation |",
                      "|---|---:|---:|---:|---|"])
        for name, metric in summary["metrics"].items():
            value = metric.get("value")
            display = "UNAVAILABLE" if value is None else f"{value:.4f}"
            lines.append(
                f"| {name} | {display} | {metric.get('metric_sample_count', 0)} / {metric.get('sample_count', 0)} | "
                f"{metric.get('unavailable_sample_count', 0)} | {metric.get('aggregate_method', '—')} |"
            )
        lines.append("")
    lines.extend(["## Interpretation", ""])
    if local_only:
        lines.extend([
            "- This run is limited to the checksum-pinned synthetic fixture and one Local arm.",
            "- `MOCKED_LOCAL_CLIENT` verifies the adapter/runner path only; it is not inference.",
            "- `LOCAL_LLM_CLIENT` means the local client was invoked; it does not establish benchmark acceptance.",
            "- Failed and blocked samples remain in the denominator; unavailable metrics stay unavailable.",
            "",
        ])
    else:
        lines.extend([
            "- Mock runs validate the runner, schemas, failure recording, and reporting contract only.",
            "- Failed and blocked samples remain in per-sample results. Metric denominators are reported explicitly.",
            "- No real LLM, ASR, OCR, production callback, usage persistence, or external provider was invoked.",
            "- This output is not a final A/B benchmark or production acceptance report.",
            "",
        ])
    return "\n".join(lines)


def write_report(report: dict[str, Any], output_dir: str | Path) -> tuple[Path, Path]:
    """Write only to an explicit caller-selected directory; never overwrite history."""
    destination = Path(output_dir)
    destination.mkdir(parents=True, exist_ok=True)
    run_id = str(report["run"].get("run_id", "run"))
    if report["run"].get("report_kind") == "FULL_PIPELINE":
        prefix = "full_pipeline_execution"
    else:
        prefix = "local_synthetic_evaluation" if report["run"].get("execution_mode") == "LOCAL_SYNTHETIC" else "ab_evaluation"
    json_path = destination / f"{prefix}_{run_id}.json"
    markdown_path = destination / f"{prefix}_{run_id}.md"
    if json_path.exists() or markdown_path.exists():
        raise FileExistsError("evaluation report already exists; choose a new run id or output directory")
    _write_new(json_path, json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    _write_new(markdown_path, render_markdown(report))
    return json_path, markdown_path


def _write_new(path: Path, content: str) -> None:
    with path.open("x", encoding="utf-8", newline="") as handle:
        handle.write(content)


def _spreadsheet_safe(value: Any) -> Any:
    """Prefix formula-like untrusted strings so spreadsheet apps treat them as text."""
    if not isinstance(value, str):
        return value
    if re.match(r"^[\s\x00-\x1f]*[=+@-]", value):
        return "'" + value
    return value


def write_csv_report(report: dict[str, Any], output_dir: str | Path) -> Path:
    """Export machine-readable per-sample metrics without raw prompts or outputs."""
    destination = Path(output_dir)
    destination.mkdir(parents=True, exist_ok=True)
    run = report["run"]
    run_id = str(run.get("run_id", "run"))
    if run.get("report_kind") == "FULL_PIPELINE":
        prefix = "full_pipeline_execution"
    else:
        prefix = "local_synthetic_evaluation" if run.get("execution_mode") == "LOCAL_SYNTHETIC" else "ab_evaluation"
    path = destination / f"{prefix}_{run_id}.csv"
    headers = [
        "report_status", "run_id", "dataset_id", "dataset_version", "requested_samples",
        "source_revision", "provider", "sample_id", "status", "failure_classification",
        "failure_code", "model_identifier", "model_version", "model_config_version",
        "input_fingerprint", "context_fingerprint", "inference_latency_ms",
        "input_tokens", "output_tokens", "token_source", "metric", "metric_value",
        "metric_status", "numerator", "denominator", "metric_reason",
        "aggregate_sample_count", "aggregate_unavailable_sample_count", "aggregate_method",
    ]
    if path.exists():
        raise FileExistsError("evaluation CSV already exists; choose a new run id or output directory")
    with path.open("x", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=headers, extrasaction="ignore")
        writer.writeheader()
        aggregate = report.get("aggregate", {})
        for item in run.get("results", []):
            metrics = item.get("metrics", {}) or {"": {}}
            usage = item.get("usage") or {}
            for metric_name, metric in metrics.items():
                summary = aggregate.get(item.get("provider"), {}).get("metrics", {}).get(metric_name, {})
                row = {
                    "report_status": report.get("report_status"),
                    "run_id": run_id,
                    "dataset_id": run.get("dataset", {}).get("dataset_id"),
                    "dataset_version": run.get("dataset", {}).get("dataset_version"),
                    "requested_samples": run.get("dataset", {}).get("sample_count"),
                    "source_revision": run.get("source_revision"),
                    "provider": item.get("provider"),
                    "sample_id": item.get("sample_id"),
                    "status": item.get("status"),
                    "failure_classification": item.get("failure_classification"),
                    "failure_code": item.get("failure_code"),
                    "model_identifier": item.get("model_identifier"),
                    "model_version": item.get("model_version"),
                    "model_config_version": item.get("model_config_version"),
                    "input_fingerprint": item.get("input_fingerprint"),
                    "context_fingerprint": item.get("context_fingerprint"),
                    "inference_latency_ms": item.get("inference_latency_ms"),
                    "input_tokens": usage.get("input_tokens"),
                    "output_tokens": usage.get("output_tokens"),
                    "token_source": usage.get("token_source"),
                    "metric": metric_name,
                    "metric_value": metric.get("value"),
                    "metric_status": metric.get("status"),
                    "numerator": metric.get("numerator"),
                    "denominator": metric.get("denominator"),
                    "metric_reason": metric.get("reason"),
                    "aggregate_sample_count": summary.get("sample_count"),
                    "aggregate_unavailable_sample_count": summary.get("unavailable_sample_count"),
                    "aggregate_method": summary.get("aggregate_method"),
                }
                writer.writerow({key: _spreadsheet_safe(value) for key, value in row.items()})
    return path
