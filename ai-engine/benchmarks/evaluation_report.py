"""Machine-readable JSON and Markdown reports; no PDF dependency is added."""

from __future__ import annotations

import json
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


def compare_runs(left: dict[str, Any], right: dict[str, Any]) -> dict[str, Any]:
    """Compare two recorded runs over the same dataset and matching input contexts."""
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
    lines = [
        "# SmartRec A/B Evaluation Report",
        "",
        f"**Status:** `{report['report_status']}`",
        "",
        "This report is generated from the recorded run object. Mock output, harness time, and synthetic labels are not model quality or inference measurements.",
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
        "## Per-sample outcomes",
        "",
        "| Sample | Provider | Status | Failure class | Input fingerprint |",
        "|---|---|---|---|---|",
    ]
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
    lines.extend([
        "## Interpretation",
        "",
        "- Mock runs validate the runner, schemas, failure recording, and reporting contract only.",
        "- Failed and blocked samples remain in per-sample results. Metric denominators are reported explicitly.",
        "- No real LLM, ASR, OCR, production callback, usage persistence, or external provider was invoked.",
        "- This output is not a final A/B benchmark or production acceptance report.",
        "",
    ])
    return "\n".join(lines)


def write_report(report: dict[str, Any], output_dir: str | Path) -> tuple[Path, Path]:
    """Write only to an explicit caller-selected directory; never overwrite history implicitly."""
    destination = Path(output_dir)
    destination.mkdir(parents=True, exist_ok=True)
    run_id = str(report["run"].get("run_id", "run"))
    json_path = destination / f"ab_evaluation_{run_id}.json"
    markdown_path = destination / f"ab_evaluation_{run_id}.md"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    markdown_path.write_text(render_markdown(report), encoding="utf-8")
    return json_path, markdown_path
